/* SPDX-License-Identifier: ISC
 * Restricted entry point for the packaged LibreSSL nc(1) TLS client.
 * fd 3 is already connected. Never consult a default CA, PATH or a
 * user-supplied command option. libtls verifies the peer before the
 * first application byte is exchanged by nc's upstream poll loop.
 */
#include <fcntl.h>
#include <sys/prctl.h>

static int saw_tls_eof;

int
main(int argc, char **argv)
{
	struct tls_config *cfg;
	struct tls *ctx;
	const char *roots = getenv("NEKO_TLS_CA_FILE");

	if (argc != 4 || !argv[1][0] || !roots || !roots[0])
		errx(1, "TLS peer or Android CA store is missing");
	/* wget may time out or be cancelled while the server is silent. */
	if (prctl(PR_SET_PDEATHSIG, SIGTERM) < 0 || getppid() != atoi(argv[3]))
		errx(1, "TLS parent went away");
	signal(SIGPIPE, SIG_IGN);
	cfg = tls_config_new();
	if (!cfg || tls_config_set_ca_file(cfg, roots) < 0)
		errx(1, "cannot read Android CA store");
	ctx = tls_client();
	if (!ctx || tls_configure(ctx, cfg) < 0)
		errx(1, "cannot configure verified TLS");
	/* The nc(1) stream pump uses nonblocking sockets. In its one-peer
	 * mode it returns after draining remote EOF. */
	int fl = fcntl(3, F_GETFL);
	if (fl < 0 || fcntl(3, F_SETFL, fl | O_NONBLOCK) < 0)
		err(1, "TLS socket");
	tls_setup_client(ctx, 3, argv[1]);
	lflag = 1; /* stop after draining the last server bytes */
	Nflag = strcmp(argv[2], "control") == 0;
	readwrite(3, ctx);
	int clean_eof = saw_tls_eof && tls_close(ctx) == 0;
	tls_free(ctx);
	tls_config_free(cfg);
	/* For a close-delimited entity the caller must distinguish a clean
	 * authenticated TLS end from a truncated record / raw TCP EOF. */
	return clean_eof ? 0 : 1;
}
