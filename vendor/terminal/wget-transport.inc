/* SPDX-License-Identifier: GPL-2.0-only
 * Included in the pinned BusyBox wget. Keep its connected socket (and hence
 * its Android-aware resolver, port and timeout selection). Never search PATH.
 */
static void spawn_ssl_client(const char *host, int network_fd, int flags)
{
	char *self, *helper, *name, *end, *zone;
	int sp[2], pid;
	char parent[32];
	snprintf(parent, sizeof(parent), "%ld", (long)getpid());
	volatile int child_failed = 0;

	if (option_mask32 & WGET_OPT_NO_CHECK_CERT)
		bb_simple_error_msg_and_die("TLS verification cannot be disabled");
	self = xmalloc_readlink("/proc/self/exe");
	if (!self || !strrchr(self, '/'))
		bb_simple_error_msg_and_die("cannot locate packaged TLS helper");
	*strrchr(self, '/') = '\0';
	helper = concat_path_file(self, "libneko_tls.so");
	free(self);

	/* URL authority may carry :port, or brackets/scope for an IPv6 literal.
	 * The SAN reference is the original DNS name or bare IP, not its port. */
	name = xstrdup(host + (*host == '['));
	if (*host == '[') {
		end = strchr(name, ']');
		if (!end) bb_simple_error_msg_and_die("invalid IPv6 authority");
		*end = '\0';
		zone = strchr(name, '%');
		if (zone) *zone = '\0';
	} else if ((end = strchr(name, ':')) != NULL)
		*end = '\0';
	if (!*name) bb_simple_error_msg_and_die("missing TLS peer name");
	if (socketpair(AF_UNIX, SOCK_STREAM, 0, sp))
		bb_simple_perror_msg_and_die("socketpair");
	fflush_all();
	pid = xvfork();
	if (!pid) {
		/* Do not run libc exit handlers or mutate the parent's heap in a
		 * vfork child. Set up stdin/out first; fd 3 may be sp[0]. */
		close(sp[0]);
		if (dup2(sp[1], 0) >= 0 && dup2(sp[1], 1) >= 0 &&
		    dup2(network_fd, 3) >= 0) {
			if (sp[1] > 3) close(sp[1]);
			if (network_fd > 3) close(network_fd);
			execl(helper, "neko-wget-tls", name,
			      flags & TLSLOOP_EXIT_ON_LOCAL_EOF ? "control" : "data",
			      parent, (char *)NULL);
		}
		child_failed = 1;
		_exit(1);
	}
	free(helper);
	free(name);
	close(sp[1]);
	if (child_failed)
		bb_simple_error_msg_and_die("cannot start packaged TLS helper");
	/* Helper setup/verification may fail before the parent's first write.
	 * Report that as a regular wget error, not process death by SIGPIPE. */
	signal(SIGPIPE, SIG_IGN);
	G.tls_child = pid;
	xmove_fd(sp[0], network_fd);
}
