// Classify the resident anonymous pages of a process: zero-filled, same-word-filled, low-entropy, other.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <fcntl.h>
#include <unistd.h>
int main(int argc, char **argv) {
  char p[64]; snprintf(p, 64, "/proc/%s/maps", argv[1]); FILE *m = fopen(p, "r");
  snprintf(p, 64, "/proc/%s/mem", argv[1]); int mem = open(p, O_RDONLY);
  snprintf(p, 64, "/proc/%s/pagemap", argv[1]); int pm = open(p, O_RDONLY);
  if (!m || mem < 0 || pm < 0) { perror("open"); return 1; }
  char line[512]; unsigned long present = 0, zero = 0, same = 0, low = 0, other = 0, swapped = 0, notpresent = 0;
  uint64_t buf[512];
  while (fgets(line, 512, m)) {
    unsigned long a, b; char perm[8], path[256] = ""; unsigned long off; char dev[16]; unsigned long ino;
    int n = sscanf(line, "%lx-%lx %7s %lx %15s %lu %255s", &a, &b, perm, &off, dev, &ino, path);
    if (n < 6 || perm[1] != 'w') continue;
    if (path[0] && strcmp(path, "[heap]")) continue;       // anonymous writable only
    for (unsigned long v = a; v < b; v += 4096) {
      uint64_t e; if (pread(pm, &e, 8, (v / 4096) * 8) != 8) continue;
      if (e >> 62 & 1) { swapped++; continue; }
      if (!(e >> 63 & 1)) { notpresent++; continue; }
      if (pread(mem, buf, 4096, v) != 4096) continue;
      present++;
      int allsame = 1; for (int i = 1; i < 512; i++) if (buf[i] != buf[0]) { allsame = 0; break; }
      if (allsame) { if (buf[0] == 0) zero++; else same++; continue; }
      int nz = 0; for (int i = 0; i < 512; i++) if (buf[i]) nz++;
      if (nz <= 32) low++; else other++;
    }
  }
  printf("anon writable: present %lu MiB (zero-filled %lu, same-word %lu, <=32 non-zero words of 512: %lu, other %lu MiB); never touched %lu MiB; swapped %lu MiB\n",
    present / 256, zero / 256, same / 256, low / 256, other / 256, notpresent / 256, swapped / 256);
  return 0;
}
