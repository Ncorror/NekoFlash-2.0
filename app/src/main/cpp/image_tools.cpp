// Streaming host/Android image tools. Only regular output files, never a device.
// Layouts: AOSP fs_mgr/liblp/metadata_format.h and update_engine/update_metadata.proto.
#define _FILE_OFFSET_BITS 64
#include "super_part.h"
#include "image_rollback.h"
#include <sys/resource.h>
#include <algorithm>
#include <array>
#include <cerrno>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <memory>
#include <cctype>
#include <utility>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <limits.h>
#include <map>
#include <set>
#include <string>
#include <vector>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>
#include <zlib.h>

namespace {
using namespace std;
using U = uint64_t;
using Bytes = vector<uint8_t>;
constexpr size_t BUFSIZE = 128 * 1024;
constexpr U LIMIT = 64 * 1024 * 1024;
volatile sig_atomic_t stopped;
void stop(int) { stopped = 1; }
void check(bool ok, const char* why = "bad metadata") {
    if (stopped) throw "cancelled";
    if (!ok) throw why;
}
U add(U a, U b) { check(a <= INT64_MAX && b <= INT64_MAX - a); return a + b; }
U mul(U a, U b) { check(!a || b <= INT64_MAX / a); return a * b; }
U le(const uint8_t* p, int n = 4) {
    U v = 0;
    while (n) v = (v << 8) | p[--n];
    return v;
}
U be(const uint8_t* p, int n) {
    U v = 0;
    while (n--) v = (v << 8) | *p++;
    return v;
}
void put(int fd, const uint8_t* p, size_t n) {
    while (n) {
        ssize_t r = write(fd, p, n);
        check(r > 0, errno == ENOSPC ? "insufficient free space" : "output write failed");
        p += r;
        n -= r;
    }
}
struct Fd {
    int fd;
    explicit Fd(int f) : fd(f) {}
    Fd(const Fd&) = delete;
    ~Fd() { if (fd >= 0) close(fd); }
};
void readExact(int fd, uint8_t* p, size_t n) {
    while (n) {
        ssize_t r = read(fd, p, n);
        check(r > 0, "truncated input");
        p += r;
        n -= r;
    }
}
void progress(U done, U total) {
    static int last = -1;
    // A SAF pipe may not know its total. Keep reporting consumed input, but
    // bound the event rate and never invent a percentage or an ETA.
    static U lastUnknown = 0;
    if (!total) {
        if (done && done - lastUnknown < 16 * 1024 * 1024) return;
        lastUnknown = done;
    }
    int percent = total ? int(100.0 * done / total) : 0;
    if (!total || percent != last) {
        fprintf(stderr, "RAW %llu %llu\n", (unsigned long long)done, (unsigned long long)total);
        last = percent;
    }
}

// Use the bundled, pinned BusyBox directly. No shell expansion or PATH lookup.
string box;
struct Filter {
    int output = -1;
    pid_t pid = -1;
    Filter(int input, const char* name, bool hash = false) {
        int fds[2];
        check(pipe2(fds, O_CLOEXEC) == 0, "filter failed");
        Fd writer(fds[1]);
        pid = fork();
        if (!pid) {
            if (dup2(input, STDIN_FILENO) < 0 || dup2(fds[1], STDOUT_FILENO) < 0) _exit(125);
#ifdef __ANDROID__
            execl(box.c_str(), "busybox", name, hash ? nullptr : "-c", (char*)nullptr);
#else
            execlp(name, name, hash ? nullptr : "-c", (char*)nullptr);
#endif
            _exit(126);
        }
        if (pid < 0) { close(fds[0]); throw "filter failed"; }
        output = fds[0];
    }
    void finish() {
        int status = 0;
        check(waitpid(pid, &status, 0) == pid, "filter failed");
        pid = -1;
        check(WIFEXITED(status) && WEXITSTATUS(status) == 0, "filter failed");
    }
    ~Filter() {
        if (output >= 0) close(output);
        if (pid > 0) {
            kill(pid, SIGKILL);
            while (waitpid(pid, nullptr, 0) < 0 && errno == EINTR) {}
        }
    }
};
void verifyDigest(Filter& f, const uint8_t* expected) {
    uint8_t digest[64];
    readExact(f.output, digest, sizeof digest);
    f.finish();
    const char* hex = "0123456789abcdef";
    for (int i = 0; i < 32; ++i)
        check(digest[2*i] == hex[expected[i] >> 4] && digest[2*i+1] == hex[expected[i] & 15], "checksum mismatch");
}
void verify(int fd, const uint8_t* expected) {
    Filter f(fd, "sha256sum", true);
    verifyDigest(f, expected);
}
// Feed the exact input bytes to sha256sum without staging an uncompressed
// operation. The writer must close before reading the digest (EOF).
struct StreamingDigest {
    Fd writer{-1};
    unique_ptr<Filter> filter;

    StreamingDigest() {
        int fds[2];
        check(pipe2(fds, O_CLOEXEC) == 0);
        Fd reader(fds[0]);
        writer.fd = fds[1];
        filter = make_unique<Filter>(reader.fd, "sha256sum", true);
    }
    void append(const uint8_t* data, size_t size) { put(writer.fd, data, size); }
    void finish(const uint8_t* expected) {
        close(writer.fd);
        writer.fd = -1;
        verifyDigest(*filter, expected);
    }
};
void verifyData(const uint8_t* p, size_t len, const uint8_t* expected) {
    StreamingDigest digest;
    digest.append(p, len);
    digest.finish(expected);
}

// Linear part of appending 2^i four-byte words to a CRC32. Derive the
// one-word transition from ordinary zlib crc32 (available on every ABI),
// then square it. No off_t / crc32_combine64 dependency on 32-bit Android.
using CrcShift = array<uint32_t,32>;
uint32_t shiftCrc(const CrcShift& shift,uint32_t value) {
    uint32_t v = 0;
    for (size_t i=0; value; value>>=1,++i)
        if (value & 1) v ^= shift[i];
    return v;
}
const auto& wordShifts() {
    static const auto shifts = [] {
        array<CrcShift,64> powers{};
        const uint8_t zero[4]{};
        const uint32_t base = crc32(0,zero,4);
        for (unsigned j=0; j<32; ++j)
            powers[0][j] = crc32(uint32_t(1)<<j,zero,4) ^ base;
        for (size_t i=1; i<powers.size(); ++i)
            for (unsigned j=0; j<32; ++j)
                powers[i][j] = shiftCrc(powers[i-1],powers[i-1][j]);
        return powers;
    }();
    return shifts;
}

// Forward reader over either a direct image or an Android sparse container.
// Physical extents are read in source order and placed at their logical offsets.
struct Input {
    int fd;
    bool sparse = false;
    U pos = 0, left = 0, block = 0, chunks = 0, chunkHeader = 0, length = 0;
    uint32_t crc = 0, expectedCrc = 0;
    U kind = 0;
    uint8_t fill[4]{};
    Bytes buffer = Bytes(BUFSIZE);
    explicit Input(int f) : fd(f) {}
    void superHeader() {
        uint8_t h[28];
        readExact(fd,h,28);
        sparse = le(h) == 0xed26ff3a;
        if (!sparse) { pos = 28; return; }
        block = le(h+12);
        length = mul(block, le(h+16));
        chunks = le(h+20);
        expectedCrc = le(h+24);
        chunkHeader = le(h+10,2);
        check(le(h+4,2) == 1 && le(h+8,2) >= 28 && chunkHeader >= 12 &&
              block && block%4 == 0 && length && chunks, "invalid sparse header");
        readExact(fd, buffer.data(), le(h+8,2)-28);
    }
    void next() {
        check(chunks > 0, "truncated input");
        chunks--;
        uint8_t h[12];
        readExact(fd,h,12);
        readExact(fd,buffer.data(),chunkHeader-12);
        kind = le(h,2);
        left = mul(le(h+4), block);
        check(left <= length-pos, "chunk exceeds declared length");
        check(kind >= 0xcac1 && kind <= 0xcac4, "unknown sparse chunk");
        U data = kind == 0xcac1 ? left : kind == 0xcac3 ? 0 : 4;
        check(le(h+8) == data + chunkHeader);
        if (kind == 0xcac2 || kind == 0xcac4) readExact(fd,fill,4);
        if (kind == 0xcac4) check(!left && le(fill) == crc, "bad CRC32 chunk");
    }
    void take(uint8_t* p, size_t n) {
        if (!sparse) { readExact(fd,p,n); pos = add(pos,n); return; }
        while (n) {
            while (!left) next();
            size_t k = min<U>(n, left);
            if (kind == 0xcac1) readExact(fd,p,k);
            else if (kind == 0xcac3) memset(p,0,k);
            else for (size_t i = 0; i < k; ++i) p[i] = fill[(pos+i)%4];
            crc = crc32(crc,p,k);
            p += k; n -= k; left -= k; pos += k;
        }
    }
    // A skipped FILL / DONT_CARE still contributes to every subsequent CRC.
    // Combine doubling runs instead of expanding a potentially multi-TiB hole.
    void skipWords(U n) {
        uint8_t word[4]{};
        if (kind == 0xcac2)
            for (size_t i = 0; i < 4; ++i) word[i] = fill[(pos+i)%4];
        uint32_t run = crc32(0,word,4);
        U words = n/4;
        for (size_t i=0; words; ++i) {
            const auto& shift = wordShifts()[i];
            if (words & 1) crc = shiftCrc(shift,crc) ^ run;
            words >>= 1;
            if (words) run ^= shiftCrc(shift,run);
        }
        crc = crc32(crc,word,n%4);
        left -= n;
        pos += n;
    }
    void seek(U offset) {
        check(offset >= pos, "overlapping extents");
        if (!sparse && offset != pos && lseek(fd, offset, SEEK_SET) >= 0) pos = offset;
        if (sparse) check(offset <= length, "sparse length mismatch");
        while (pos < offset) {
            if (sparse) {
                while (!left) next();
                if (kind != 0xcac1) { skipWords(min(left,offset-pos)); continue; }
            }
            U n = min<U>(BUFSIZE,offset-pos);
            take(buffer.data(),sparse ? min(n,left) : n);
        }
    }
    // Listing is metadata-only. Extraction, even of a single early partition,
    // validates this same input stream before any staged output is published.
    void finishSparse() {
        if (!sparse) return;
        seek(length);
        while (chunks) next(); // Includes CRC chunks *after* the final data block.
        uint8_t extra;
        check(!stopped);
        ssize_t n = read(fd,&extra,1);
        check(n >= 0,"input read error");
        check(n == 0,"sparse length mismatch");
        check(!expectedCrc || expectedCrc == crc,"header CRC32 mismatch");
    }
    Bytes bytes(U count) {
        check(count <= LIMIT);
        Bytes v(count);
        take(v.data(),v.size());
        return v;
    }
};

struct Extent { U offset, size; };
struct Op {
    U type = UINT64_MAX, src = 0, count = 0, expanded = 0;
    vector<Extent> dst;
    Bytes hash;
};
struct Part {
    string name;
    U size = 0;
    vector<Op> ops;
    Bytes hash;
};
void validate(vector<Part>& parts) {
    set<string> names;
    check(!parts.empty() && parts.size() <= 4096, "no partitions");
    for (auto& p : parts) {
        check(!p.name.empty() && p.name.size() <= 128 && p.name[0] != '.' && names.insert(p.name).second);
        for (unsigned char c : p.name) check(isalnum(c) || c == '_' || c == '-' || c == '.');
        check(p.size && (p.hash.empty() || p.hash.size() == 32));
        vector<Extent> ordered;
        for (auto& op : p.ops) {
            check(!op.dst.empty() && (op.hash.empty() || op.hash.size() == 32));
            for (auto e : op.dst) {
                check(e.size > 0);
                op.expanded = add(op.expanded, e.size);
                ordered.push_back(e);
            }
            if (op.type == 0) check(op.expanded == op.count);
            if (op.type == 6 || op.type == 7) check(op.count == 0);
        }
        sort(ordered.begin(),ordered.end(),[](auto a,auto b){return a.offset < b.offset;});
        U end = 0;
        for (auto e : ordered) { check(end == e.offset, "incomplete partition"); end = add(end,e.size); }
        check(end == p.size, "incomplete partition");
    }
}

void verifyHeader(Bytes& h, size_t offset) {
    auto field = h.data()+offset;
    Bytes expected(field,field+32);
    memset(field,0,32);
    verifyData(h.data(),h.size(),expected.data());
}
vector<Part> readSuper(Input& in, unsigned slot) {
    in.superHeader();
    in.seek(4096);
    auto geometry = in.bytes(4096);
    const auto* g = geometry.data();
    check(le(g)==0x616c4467 && le(g+4)>=52 && le(g+4)<=4096, "invalid super");
    geometry.resize(le(g+4));
    verifyHeader(geometry,8);
    U maxSize = le(g+40), slots = le(g+44);
    check(maxSize >= 128 && maxSize <= LIMIT && slots > slot && slots <= 32, "invalid super");
    in.seek(12288 + maxSize*slot);
    auto header = in.bytes(128);
    check(le(header.data())==0x414c5030 && le(header.data()+4,2)==10, "invalid super");
    U size = le(header.data()+8);
    check(size >= 128 && size <= maxSize);
    header.resize(size);
    in.take(header.data()+128,size-128);
    verifyHeader(header,12);
    check(le(header.data()+44) <= maxSize-size);
    auto tables = in.bytes(le(header.data()+44));
    verifyData(tables.data(),tables.size(),header.data()+48);
    auto count = [&](int t){ return le(header.data()+84+t*12); };
    auto entry = [&](int t,U i,U minimum) {
        auto d = header.data()+80+t*12;
        U stride = le(d+8), offset = le(d);
        check(i<count(t) && stride >= minimum && add(offset,mul(stride,count(t)))<=tables.size());
        return tables.data()+offset+i*stride;
    };
    check(count(3)==1,"split super");
    auto device = entry(3,0,64);
    U first = mul(512,le(device,8)), last = le(device+16,8);
    check(count(0)<=4096 && count(1)<=1000000 && first >= 12288 + maxSize*slots*2);
    vector<Part> parts;
    U total = 0;
    for (U i=0;i<count(0);++i) {
        auto p = entry(0,i,52);
        U start = le(p+40), n = le(p+44);
        if (!n) continue; // An unused A/B slot has no image.
        total = add(total,n);
        check(start+n <= count(1) && total<=count(1));
        Part part;
        part.name.assign((const char*)p,strnlen((const char*)p,36));
        for (U j=0;j<n;++j) {
            auto e = entry(1,start+j,24);
            U len = mul(512,le(e,8));
            check(le(e+8)<=1);
            Op op;
            op.type = le(e+8) == 1 ? 6 : 0;
            if (!op.type) {
                check(!le(e+20),"split super");
                op.src = mul(le(e+12,8),512);
                check(op.src >= first && add(op.src,len)<=last);
                op.count = len;
            }
            op.dst.push_back({part.size,len});
            part.size = add(part.size,len);
            part.ops.push_back(move(op));
        }
        parts.push_back(move(part));
    }
    return parts;
}

// Minimal read-only protobuf wire reader for DeltaArchiveManifest v2.
struct Wire {
    const uint8_t* p;
    size_t left;
    U varint() {
        U v = 0;
        for (int shift=0;shift<64;shift+=7) {
            check(left && (shift<63 || *p<=1));
            uint8_t c = *p++; --left;
            v |= U(c & 127)<<shift;
            if (c<128) return v;
        }
        throw "bad metadata";
    }
    Wire sub(U n) {
        check(n<=left);
        Wire w{p,size_t(n)};
        p+=n; left-=n;
        return w;
    }
    Bytes digest() const { check(left == 32); return Bytes(p,p+left); }
    template<typename Callback> void fields(Callback fn) {
        while (left) {
            U key = varint();
            check(key>=8 && key<=UINT32_MAX);
            if ((key&7)==0) fn(key,varint(),Wire{nullptr,0});
            else if ((key&7)==2) { U n=varint(); fn(key,0,sub(n)); }
            else if ((key&7)==1) sub(8);
            else if ((key&7)==5) sub(4);
            else throw "bad metadata";
        }
    }
};
vector<Part> readPayload(Input& in) {
    auto header = in.bytes(24);
    auto h = header.data();
    check(!memcmp(h,"CrAU",4) && be(h+4,8)==2,"invalid payload");
    auto data = in.bytes(be(h+12,8));
    U base = add(in.pos,be(h+20,4));
    U block=4096, objects=0;
    vector<Wire> entries;
    Wire{data.data(),data.size()}.fields([&](U k,U n,Wire w) {
        if (k==3*8) block=n;
        if (k==13*8+2) { check(entries.size()<4096); entries.push_back(w); }
    });
    check(block && block%512==0 && block<=1048576);
    vector<Part> parts;
    for (auto entry : entries) {
        Part part;
        entry.fields([&](U k,U,Wire value){
            if (k==10) {
                check(value.left && value.left<=128);
                part.name.assign((const char*)value.p,value.left);
            } else if (k==58) {
                value.fields([&](U f,U n,Wire v){
                    if (f==8) part.size=n;
                    if (f==18) part.hash=v.digest();
                });
            } else if (k==66) {
                check(++objects<=500000);
                Op op;
                op.src=base;
                value.fields([&](U f,U n,Wire v){
                    if (f==8) op.type=n;
                    if (f==16) op.src=add(base,n);
                    if (f==24) op.count=n;
                    if (f==66) op.hash=v.digest();
                    if (f==50) {
                        check(++objects<=500000);
                        Extent e{0,0};
                        v.fields([&](U tag,U a,Wire){
                            if (tag==8) e.offset=mul(a,block);
                            if (tag==16) e.size=mul(a,block);
                        });
                        op.dst.push_back(e);
                    }
                });
                check(op.type==0 || op.type==1 || op.type==6 || op.type==7 || op.type==8,"delta payload");
                check(op.type==6 || op.type==7 || op.count>0);
                add(op.src,op.count);
                part.ops.push_back(move(op));
            }
        });
        if (part.size || !part.ops.empty()) parts.push_back(move(part));
    }
    return parts;
}

struct Temp {
    string path;
    int fd;
    struct stat identity{};
    explicit Temp(const string& destination) {
        path=destination+".part-XXXXXX";
        fd=mkstemp(path.data());
        if (fd<0) throw errno==ENOSPC ? "insufficient free space" : "output write failed";
        if (fstat(fd,&identity) || fcntl(fd,F_SETFD,FD_CLOEXEC)<0) {
            close(fd); unlink(path.c_str()); throw "output write failed";
        }
    }
    void park() {
        if (fd<0) return;
        int old=fd; fd=-1;
        if (close(old)<0) throw "output write failed";
    }
    void seal() {
        check(fsync(fd)==0,"output write failed");
        // Check close on the data writer but preserve ownership for rollback
        // if publication subsequently fails (e.g. a destination collision).
        int writer=fd;
        fd=fcntl(writer,F_DUPFD_CLOEXEC,0);
        if (fd<0) { fd=writer; throw "output write failed"; }
        check(close(writer)==0,"output write failed");
    }
    ~Temp() {
        if (fd<0) {
            if (!path.empty()) image_discard_closed(path.c_str(),&identity);
        } else {
            if (!path.empty()) image_truncate_owned_fd(fd,path.c_str(),&identity);
            close(fd);
            if (!path.empty() && image_owned_name(path.c_str(),&identity)) unlink(path.c_str());
        }
    }
    void releasedAs(const string& destination) {
        path.clear(); // The no-replace rename has now committed.
        if (fd>=0) {
            int old=fd; fd=-1;
            if (close(old)<0) {
                image_discard_closed(destination.c_str(),&identity);
                throw "output write failed";
            }
        }
    }
};

void publish(const string& tmp,const string& dst,bool directory = false) {
    check(!stopped);
#ifdef SYS_renameat2
    if (syscall(SYS_renameat2,AT_FDCWD,tmp.c_str(),AT_FDCWD,dst.c_str(),1 /* RENAME_NOREPLACE */)==0) return;
    if (errno!=ENOSYS && errno!=EINVAL && errno!=EOPNOTSUPP)
        throw errno==EEXIST ? "destination already exists" : "output write failed";
#endif
    // Older Android shared storage lacks RENAME_NOREPLACE. Reserve the name
    // only after verification, and undo the reservation on error/cancellation.
    Fd reserve(directory ? -1 : open(dst.c_str(),O_WRONLY|O_CREAT|O_EXCL|O_CLOEXEC,0600));
    if (directory ? mkdir(dst.c_str(),0700)!=0 : reserve.fd<0)
        throw errno==EEXIST ? "destination already exists" : "output write failed";
    // Some shared filesystems refuse to unlink an open file on rollback.
    if (reserve.fd>=0) { close(reserve.fd); reserve.fd=-1; }
    if (stopped || rename(tmp.c_str(),dst.c_str())!=0) {
        if (directory) rmdir(dst.c_str()); else unlink(dst.c_str());
        check(false,"output write failed");
    }
}
void number(int fd,U n,int width=4) {
    check(n<=UINT32_MAX);
    uint8_t p[4]={};
    for (int i=0;i<width;i++) {p[i]=n&255; n>>=8;}
    put(fd,p,width);
}
void encode(int input,const string& dst,U expected) {
    Temp out(dst);
    int f=out.fd;
    constexpr size_t block=4096;
    number(f,0xed26ff3a); number(f,1,2); number(f,0,2); number(f,28,2); number(f,12,2);
    number(f,block); number(f,0); number(f,0); number(f,0);
    U blocks=0,chunks=0,run=0;
    uint32_t fill=0;
    bool same=false;
    Bytes raw(1024*1024);
    auto flush=[&]{
        if (!run) return;
        number(f,same?0xcac2:0xcac1,2); number(f,0,2); number(f,run);
        number(f,12+(same?4:run*block));
        if (same) number(f,fill); else put(f,raw.data(),run*block);
        ++chunks;
        run=0;
    };
    Bytes buf(block);
    progress(0,expected);
    while (true) {
        size_t used=0;
        while (used<block) {
            ssize_t n=read(input,buf.data()+used,block-used);
            check(n>=0,"input read error");
            if (!n) break;
            used+=n;
        }
        if (!used) break;
        check(used==block && blocks<UINT32_MAX,"unaligned raw");
        if (!blocks) check(le(buf.data())!=0xed26ff3a,"already sparse");
        bool repeat=!memcmp(buf.data(),buf.data()+4,block-4);
        uint32_t word=le(buf.data());
        if (run && (repeat!=same || (repeat && fill!=word) || (!repeat && run==raw.size()/block))) flush();
        same=repeat; fill=word;
        if (!repeat) memcpy(raw.data()+run*block,buf.data(),block);
        ++run; ++blocks;
        progress(blocks*block,expected);
    }
    check(blocks && (!expected || expected==blocks*block),"unaligned raw");
    flush();
    check(lseek(f,16,SEEK_SET)==16,"output write failed");
    number(f,blocks); number(f,chunks);
    out.seal();
    publish(out.path,dst);
    out.releasedAs(dst);
}

struct Job { Part* part; Op* op; };
void extract(Input& in,vector<Part>& parts, const string& dst,const set<string>& selected,bool directory) {
    U total=0,done=0;
    vector<Job> jobs;
    vector<Part*> chosen;
    for (auto& p:parts) {
        if (!selected.empty() && !selected.count(p.name)) continue;
        chosen.push_back(&p);
        total=add(total,p.size);
        for (auto& op:p.ops) jobs.push_back({&p,&op});
    }
    check(!chosen.empty() && (selected.empty() || chosen.size()==selected.size()),"unknown partition");
    check(directory || chosen.size()==1,"select partition");
    sort(jobs.begin(),jobs.end(),[](Job a,Job b){return a.op->src<b.op->src;});
    size_t slash=dst.find_last_of('/');
    string parent=slash==string::npos ? "." : slash==0 ? "/" : dst.substr(0,slash);
    struct statvfs space{};
    check(statvfs(parent.c_str(),&space)==0 && space.f_frsize && (total-1)/space.f_frsize<space.f_bavail,
          "insufficient free space");
    map<Part*,Temp*> files;
    // Keep an original rollback handle for common selections. Do not spend one
    // FD per partition in a large super/payload or risk exhausting low FD limits.
    struct rlimit limits{};
    const bool pinSet = !getrlimit(RLIMIT_NOFILE,&limits) && limits.rlim_cur>=64 &&
                         chosen.size()<=16;
    string folder=dst+".part-XXXXXX";
    if (directory && !mkdtemp(folder.data())) throw "output write failed";
    try {
        vector<unique_ptr<Temp>> temps;
        for (auto p:chosen) {
            auto out=make_unique<Temp>(directory ? folder+"/"+p->name : dst);
            files[p]=out.get();
            if (!pinSet) out->park();
            temps.push_back(move(out));
        }
        progress(0,total);
        Bytes buf(BUFSIZE);
        for (auto job:jobs) {
            auto& op=*job.op;
            const auto* file=files.at(job.part);
            Fd target(open(file->path.c_str(),O_WRONLY|O_NOFOLLOW|O_CLOEXEC|O_NONBLOCK));
            struct stat targetId{};
            check(target.fd>=0 && !fstat(target.fd,&targetId) && image_same_inode(&targetId,&file->identity),
                  "output write failed");
            if (op.count) in.seek(op.src);
            unique_ptr<Filter> decoder;
            unique_ptr<Temp> packed;
            // Keep at most one compressed operation on disk. A bounded reader enforces
            // the manifest's exact decoded length, even for malformed compressed data.
            unique_ptr<StreamingDigest> rawDigest;
            if (op.type==1 || op.type==8) {
                // Only final images need same-volume staging. Android shared storage
                // can reject I/O on open, unlinked files. Both app entry points set
                // TMPDIR to private storage. A standalone caller without TMPDIR
                // keeps the scratch file named until Temp closes it.
                const char* tmp=getenv("TMPDIR");
                if (tmp && tmp[0]=='/') {
                    packed=make_unique<Temp>(string(tmp)+"/neko-ota");
                    check(unlink(packed->path.c_str())==0,"output write failed");
                    packed->path.clear();
                } else {
                    packed=make_unique<Temp>(parent+"/.neko-ota");
                }
                for (U n=op.count;n;) {
                    size_t k=min<U>(n,buf.size());
                    in.take(buf.data(),k);
                    put(packed->fd,buf.data(),k);
                    n-=k;
                }
                check(lseek(packed->fd,0,SEEK_SET)==0);
                if (!op.hash.empty()) {
                    verify(packed->fd,op.hash.data());
                    check(lseek(packed->fd,0,SEEK_SET)==0);
                }
                decoder=make_unique<Filter>(packed->fd,op.type==1?"bunzip2":"unxz");
            } else if (!op.hash.empty()) {
                // ZERO/DISCARD have no input blob. Never hash synthesized output.
                rawDigest=make_unique<StreamingDigest>();
            }
            for (auto e:op.dst) {
                check(lseek(target.fd,e.offset,SEEK_SET)>=0,"output write failed");
                for (U n=e.size;n;) {
                    size_t k=min<U>(n,buf.size());
                    if (decoder) readExact(decoder->output,buf.data(),k);
                    else if (!op.type) {
                        in.take(buf.data(),k);
                        if (rawDigest) rawDigest->append(buf.data(),k);
                    }
                    else memset(buf.data(),0,k);
                    put(target.fd,buf.data(),k);
                    done+=k;
                    n-=k;
                    progress(done,total);
                }
            }
            if (rawDigest) rawDigest->finish(op.hash.data());
            if (decoder) {
                check(read(decoder->output,buf.data(),1)==0,"filter failed");
                decoder->finish();
            }
        }
        in.finishSparse();
        for (auto p:chosen) {
            auto* file=files.at(p);
            Fd f(open(file->path.c_str(),O_RDWR|O_CLOEXEC|O_NOFOLLOW|O_NONBLOCK));
            struct stat st{};
            check(f.fd>=0 && !fstat(f.fd,&st) && image_same_inode(&st,&file->identity) &&
                  U(st.st_size)==p->size && !fsync(f.fd),"output write failed");
            if (!p->hash.empty()) verify(f.fd,p->hash.data());
        }
        if (directory) {
            for (size_t i=0;i<chosen.size();i++) {
                string name=folder+"/"+chosen[i]->name+".img";
                publish(temps[i]->path,name);
                temps[i]->path=name;
            }
            // Check every held descriptor before exposing the verified directory.
            for (auto& t:temps) t->park();
            publish(folder,dst,true);
            for (auto& t:temps) t->path.clear();
        } else {
            publish(temps.front()->path,dst);
            temps.front()->releasedAs(dst);
        }
    } catch (...) {
        if (directory) rmdir(folder.c_str());
        throw;
    }
}
} // namespace

int main(int argc,char** argv) {
    try {
        struct sigaction action{};
        action.sa_handler=stop;
        sigemptyset(&action.sa_mask);
        sigaction(SIGTERM,&action,nullptr);
        sigaction(SIGINT,&action,nullptr);
        sigaction(SIGHUP,&action,nullptr);
        signal(SIGPIPE,SIG_IGN);
#ifdef __ANDROID__
        char self[PATH_MAX];
        ssize_t n=readlink("/proc/self/exe",self,sizeof self);
        check(n>0 && n<ssize_t(sizeof self),"filter failed");
        box=string(self,n);
        box=box.substr(0,box.rfind('/')+1)+"libneko_busybox.so";
#endif
        string cmd=argv[0];
        cmd=cmd.substr(cmd.find_last_of('/')+1);
        int i=1;
        if (cmd!="lpunpack" && cmd!="img2simg" && cmd!="payload-dumper" && i<argc) cmd=argv[i++];
        bool list=false,single=false;
        unsigned slot=0;
        U expected=0;
        set<string> names;
        while (i<argc) {
            string arg=argv[i];
            if (arg=="--list" || arg=="-l") list=true;
            else if (arg=="--single") single=true;
            else if (arg=="-p" && i+1<argc) names.insert(argv[++i]);
            else if (arg=="--slot" && i+1<argc) slot=stoul(argv[++i]);
            else if (arg=="--size" && i+1<argc) expected=stoull(argv[++i]);
            else break;
            ++i;
        }
        if (argc-i!=(list?1:2) || (cmd!="img2simg" && cmd!="lpunpack" && cmd!="payload-dumper") ||
            (cmd=="img2simg" && list)) {
            fprintf(stderr,"img2simg RAW.img SPARSE.img\nlpunpack [--slot N] [--list | -p NAME] SUPER.img [NEW_DIR]\npayload-dumper [--list | -p NAME] payload.bin [NEW_DIR]\n");
            return 2;
        }
        string src=argv[i++];
        if (cmd=="lpunpack") check(!is_super_part(src.c_str()), "select a complete super.img, not a numbered part");
        Fd source(src=="-" ? dup(0) : open(src.c_str(),O_RDONLY|O_CLOEXEC));
        check(source.fd>=0,"input read error");
        if (cmd=="img2simg") {
            struct stat st{};
            if (!expected && !fstat(source.fd,&st) && S_ISREG(st.st_mode)) expected=st.st_size;
            encode(source.fd,argv[i],expected);
        } else {
            Input input(source.fd);
            auto parts=cmd=="lpunpack" ? readSuper(input,slot) : readPayload(input);
            validate(parts);
            if (list) {
                fprintf(stderr,"Metadata only; image data has not been verified.\n");
                for (const auto& p:parts) printf("PART %llu %s\n",(unsigned long long)p.size,p.name.c_str());
                return 0;
            }
            extract(input,parts,argv[i],names,!single);
        }
        fprintf(stderr,"DONE\n");
        return 0;
    } catch (const char* reason) {
        fprintf(stderr,"images: %s\n",reason);
        return stopped?130:1;
    } catch (...) {
        fprintf(stderr,"images: bad metadata\n");
        return 1;
    }
}
