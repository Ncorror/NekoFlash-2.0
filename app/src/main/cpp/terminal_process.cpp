// Private process group per command. All memory and JNI work happens before fork.
// Only the owning IO coroutine reads, writes, cancels and reaps this child.
#include <jni.h>
#include <cerrno>
#include <csignal>
#include <cstring>
#include <cstdio>
#include <fcntl.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>
#include <vector>

namespace {
struct Args {
    std::vector<char> bytes;
    std::vector<char*> parts;
    Args(JNIEnv* env, jbyteArray input) : bytes(env->GetArrayLength(input) + 1) {
        env->GetByteArrayRegion(input, 0, static_cast<jsize>(bytes.size()-1), reinterpret_cast<jbyte*>(bytes.data()));
        for (size_t i = 0; i + 1 < bytes.size(); i += strlen(bytes.data()+i)+1)
            parts.push_back(bytes.data()+i);
        parts.push_back(nullptr);
    }
};
struct Fd {
    int fd = -1;
    ~Fd() { if (fd >= 0) close(fd); }
};
int error(JNIEnv* env, const char* message) {
    env->ThrowNew(env->FindClass("java/io/IOException"), message);
    return -1;
}
}
#define NF_FN(name) Java_ru_forum_adbfastboottool_NativeTerminal_##name
extern "C" JNIEXPORT jlong JNICALL NF_FN(start)(
    JNIEnv* env, jobject, jbyteArray args, jbyteArray vars, jbyteArray dir, jboolean interactive, jint rows, jint columns) {
    Args command(env,args), environment(env,vars), folder(env,dir);
    if (!command.parts[0] || !folder.parts[0]) return error(env,"Empty terminal command");
    Fd master, slave, input;
    if (interactive) {
        master.fd = open("/dev/ptmx", O_RDWR | O_NOCTTY | O_CLOEXEC);
        int n = 0, unlock = 0;
        if (master.fd < 0 || ioctl(master.fd, TIOCSPTLCK, &unlock) || ioctl(master.fd,TIOCGPTN,&n))
            return error(env,"Cannot open a pseudo-terminal");
        char path[64];
        snprintf(path,sizeof(path),"/dev/pts/%d",n);
        slave.fd = open(path, O_RDWR | O_CLOEXEC | O_NOCTTY);
        if (slave.fd < 0) return error(env,"Cannot open the slave terminal");
        // The Android shell can spend almost 80 columns on HOSTNAME + private HOME
        // alone. Let the inline view wrap normal commands before mksh scrolls its
        // editing window horizontally and sends a partial line redraw.
        winsize size{static_cast<unsigned short>(rows),static_cast<unsigned short>(columns),0,0};
        ioctl(slave.fd,TIOCSWINSZ,&size);
        termios settings{};
        if (!tcgetattr(slave.fd,&settings)) {
#ifdef IUTF8
            settings.c_iflag |= IUTF8;
#endif
            tcsetattr(slave.fd,TCSANOW,&settings);
        }
    } else {
        int fds[2];
        if (pipe2(fds,O_CLOEXEC)) return error(env,"Cannot open shell output");
        master.fd=fds[0]; slave.fd=fds[1];
        input.fd=open("/dev/null",O_RDONLY | O_CLOEXEC);
        if (input.fd < 0) return error(env,"Cannot close command input");
    }
    if (fcntl(master.fd,F_SETFL,O_NONBLOCK)<0) return error(env,"Cannot configure terminal");
    char** argv=command.parts.data();
    char** envp=environment.parts.data();
    const char* cwd=folder.parts.front();
    const pid_t child = fork();
    if (child < 0) return error(env,"Cannot create shell");
    if (child == 0) {
        if (setsid()<0 || (interactive && ioctl(slave.fd,TIOCSCTTY,0)<0) ||
            chdir(cwd)<0 || dup2(interactive ? slave.fd : input.fd,0)<0 ||
            dup2(slave.fd,1)<0 || dup2(slave.fd,2)<0) _exit(126);
        sigset_t empty;
        sigemptyset(&empty);
        sigprocmask(SIG_SETMASK,&empty,nullptr);
        struct sigaction action{};
        action.sa_handler = SIG_DFL;
        sigemptyset(&action.sa_mask);
        for (int s : {SIGINT,SIGQUIT,SIGHUP,SIGPIPE,SIGTSTP,SIGTTIN,SIGTTOU,SIGCHLD})
            sigaction(s,&action,nullptr);
        execve(argv[0],argv,envp);
        _exit(errno == ENOENT ? 127 : 126);
    }
    const auto fd=master.fd;
    master.fd=-1;
    return (static_cast<jlong>(child)<<32) | static_cast<unsigned>(fd);
}

extern "C" JNIEXPORT void JNICALL NF_FN(resize)(JNIEnv*, jobject, jint fd, jint rows, jint columns) {
    winsize size{static_cast<unsigned short>(rows),static_cast<unsigned short>(columns),0,0};
    ioctl(fd, TIOCSWINSZ, &size);
}

extern "C" JNIEXPORT jint JNICALL NF_FN(receive)(JNIEnv* env,jobject,jint fd,jbyteArray buffer) {
    pollfd p{fd,POLLIN,0};
    int ready=poll(&p,1,45);
    if (!ready || (ready<0 && errno==EINTR)) return 0;
    if (ready<0) return error(env,"Terminal poll failed");
    jbyte bytes[8192];
    auto length=env->GetArrayLength(buffer);
    const auto n=read(fd,bytes,length<8192?length:8192);
    if (n<0 && (errno==EINTR || errno==EAGAIN)) return 0;
    if (n==0 || (n<0 && errno==EIO)) return -1;
    if (n<0) return error(env,"Terminal read failed");
    env->SetByteArrayRegion(buffer,0,static_cast<jsize>(n),bytes);
    return static_cast<jint>(n);
}

extern "C" JNIEXPORT jint JNICALL NF_FN(send)(JNIEnv* env,jobject,jint fd,jbyteArray array,jint offset) {
    jbyte bytes[4096];
    const int left=env->GetArrayLength(array)-offset;
    if (offset<0 || left<=0) return error(env,"Invalid input offset");
    const int length=left<4096?left:4096;
    env->GetByteArrayRegion(array,offset,length,bytes);
    const auto n=write(fd,bytes,length);
    if (n<0 && (errno==EINTR || errno==EAGAIN)) return 0;
    if (n<0) return error(env,"Terminal write failed");
    return static_cast<jint>(n);
}

// Do not reap until the output pipe closes. This also pins the group ID while
// children still own the pipe. Cancellation must never signal a recycled PID.
extern "C" JNIEXPORT jint JNICALL NF_FN(finish)(JNIEnv* env,jobject,jint pid,jint fd,jboolean cancel) {
    if (pid<=1) return error(env,"Invalid terminal PID");
    if (cancel) {
        pid_t foreground=tcgetpgrp(fd);
        if (foreground>1 && foreground!=getpgrp()) kill(-foreground,SIGKILL);
        kill(-pid,SIGKILL);
        kill(pid,SIGKILL);
    }
    // A privileged shell may reject signals. Hang up its PTY before waiting
    // and release the session owner even if the child has not exited yet.
    if (cancel && fd>=0) close(fd);
    int status=0;
    int r;
    do { r=waitpid(pid,&status,WNOHANG); } while (r<0 && errno==EINTR);
    if (r==0) return -1;
    if (!cancel && fd>=0) close(fd);
    if (r<0) return 125;
    return WIFEXITED(status)?WEXITSTATUS(status):128+WTERMSIG(status);
}
