#include <sys/prctl.h>
#include <unistd.h>
#include <stdio.h>
int main(int c, char **v) { if (prctl(41 /*PR_SET_THP_DISABLE*/, 1, 0, 0, 0)) perror("prctl"); execvp(v[1], v + 1); perror("exec"); return 127; }
