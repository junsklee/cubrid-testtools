#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
/* syncw FILE MODE N: N 4 KiB appends; MODE fsync|fdatasync|osync|none. Prints seconds. */
int main(int c, char **v) {
  char buf[4096]; memset(buf, 'x', sizeof buf);
  int n = atoi(v[3]);
  int fl = O_CREAT | O_WRONLY | O_TRUNC | (strcmp(v[2], "osync") ? 0 : O_SYNC);
  int fd = open(v[1], fl, 0644); if (fd < 0) { perror("open"); return 1; }
  struct timespec a, b; clock_gettime(CLOCK_MONOTONIC, &a);
  for (int i = 0; i < n; i++) {
    if (write(fd, buf, sizeof buf) != sizeof buf) { perror("write"); return 1; }
    if (!strcmp(v[2], "fsync") && fsync(fd)) { perror("fsync"); return 1; }
    if (!strcmp(v[2], "fdatasync") && fdatasync(fd)) { perror("fdatasync"); return 1; }
  }
  clock_gettime(CLOCK_MONOTONIC, &b);
  printf("%.3f", (b.tv_sec - a.tv_sec) + (b.tv_nsec - a.tv_nsec) / 1e9);
  close(fd); return 0;
}
