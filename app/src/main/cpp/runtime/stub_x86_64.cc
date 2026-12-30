// x86_64 diagnostic stub for libcos_runtime.so so dual-ABI APKs install and
// run preflight checks cleanly on x86_64 emulators while arm64-v8a builds ship
// the full freestanding ColorOS 17 ARM64 runtime.
#include <stdio.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char** argv) {
    long ps = sysconf(_SC_PAGESIZE);
    if (argc >= 2 && strcmp(argv[1], "--info") == 0) {
        printf("cos_runtime arch=x86_64-stub rt_base=0x0 rt_entry=0x0 pagesz=%ld binder_domains=3 sg=1\n", ps);
        return 0;
    }
    if (argc >= 2 && strcmp(argv[1], "-b") == 0) {
        printf("ColorBox 3-Domain Binder Inspector (x86_64 emulator stub — deploy on Pixel 9 Pro arm64-v8a for live ARM64 runtime)\n");
        return 0;
    }
    fprintf(stderr, "cos_runtime: ColorOS 17 guest execution requires an arm64-v8a host (e.g. Pixel 9 Pro).\n");
    return 2;
}
