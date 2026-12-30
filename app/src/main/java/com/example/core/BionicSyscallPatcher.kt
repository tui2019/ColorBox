package com.example.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Real ARM64 ELF64 Bionic syscall scanner & static patcher.
 *
 * Mirrors Droidmony's musl fast-path technique adapted for Android 17 / ColorOS 17
 * Bionic (`linker64` and `libc.so`): scans executable PT_LOAD segments for
 * `movz x8, #nr` followed by `svc #0` matching ColorBox's intercepted syscall table
 * (COS_CALLS in runtime/calls.h), and generates a `.stubs` trampoline page mapped
 * immediately behind the library by `libcos_runtime.so` for ~2 ns direct dispatch
 * (avoiding ~450 ns seccomp SIGSYS signal overhead).
 */
object BionicSyscallPatcher {

    // Exact match with runtime/calls.h COS_CALLS()
    val interceptedSyscalls: Set<Int> = setOf(
        5, 6, 7, 8, 9, 10, 11, 12, 14, 15,
        17, 29, 34, 35, 36, 37, 38, 39, 40, 41,
        43, 45, 48, 49, 51, 52, 53, 54, 55, 56,
        78, 79, 80, 90, 91, 129, 130, 131, 134, 135,
        140, 142, 143, 144, 145, 146, 147, 148, 149, 150,
        151, 152, 158, 159, 160, 161, 162, 167, 172, 173,
        174, 175, 176, 177, 178, 198, 200, 202, 203, 204,
        205, 206, 207, 208, 209, 211, 212, 221, 222, 276,
        277, 280, 281, 291, 437, 439
    )

    private const val ELF_MAGIC = 0x464C457F
    private const val EM_AARCH64 = 183
    private const val PT_LOAD = 1
    private const val PF_X = 1
    private const val INSN_SVC_0 = 0xD4000001.toInt()

    /**
     * Scans an ARM64 ELF64 binary (e.g. guest or host Bionic `libc.so` / `linker64`)
     * without modifying it and reports all `svc #0` sites and which ones match COS_CALLS.
     */
    fun scanElf(file: File): PatchScanResult {
        if (!file.exists() || !file.canRead()) {
            return PatchScanResult(
                path = file.absolutePath,
                validArm64Elf = false,
                error = "File not readable: ${file.absolutePath}"
            )
        }
        return runCatching {
            val bytes = file.readBytes()
            scanBytes(file.absolutePath, bytes)
        }.getOrElse { ex ->
            PatchScanResult(
                path = file.absolutePath,
                validArm64Elf = false,
                error = ex.message ?: "Scan error"
            )
        }
    }

    fun scanBytes(label: String, bytes: ByteArray): PatchScanResult {
        if (bytes.size < 64) {
            return PatchScanResult(path = label, validArm64Elf = false, error = "File too small for ELF64")
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.getInt(0)
        val elfClass = bytes[4].toInt() and 0xFF
        val machine = bb.getShort(18).toInt() and 0xFFFF
        if (magic != ELF_MAGIC || elfClass != 2 || machine != EM_AARCH64) {
            return PatchScanResult(
                path = label,
                validArm64Elf = false,
                error = "Not an ARM64 ELF64 binary (machine=$machine, class=$elfClass)"
            )
        }

        val phoff = bb.getLong(32).toInt()
        val phentsize = bb.getShort(54).toInt() and 0xFFFF
        val phnum = bb.getShort(56).toInt() and 0xFFFF

        var totalSvc = 0
        var patchableSvc = 0
        var execBytes = 0L
        val syscallsFound = linkedSetOf<Int>()

        for (i in 0 until phnum) {
            val off = phoff + i * phentsize
            if (off + 56 > bytes.size) break
            val pType = bb.getInt(off)
            val pFlags = bb.getInt(off + 4)
            if (pType != PT_LOAD || (pFlags and PF_X) == 0) continue

            val fileOff = bb.getLong(off + 8).toInt()
            val fileSz = bb.getLong(off + 32).toInt()
            val end = minOf(fileOff + fileSz, bytes.size)
            if (fileOff < 0 || end <= fileOff) continue
            execBytes += (end - fileOff)

            var pos = fileOff
            while (pos + 4 <= end) {
                val insn = bb.getInt(pos)
                if (insn == INSN_SVC_0) {
                    totalSvc++
                    val nr = findPrecedingMovX8(bb, fileOff, pos)
                    if (nr != null && nr in interceptedSyscalls) {
                        patchableSvc++
                        syscallsFound.add(nr)
                    }
                }
                pos += 4
            }
        }

        return PatchScanResult(
            path = label,
            validArm64Elf = true,
            execSegmentBytes = execBytes,
            totalSvcSites = totalSvc,
            patchableFastPathSites = patchableSvc,
            seccompFallbackSites = totalSvc - patchableSvc,
            matchedSyscallNumbers = syscallsFound.sorted()
        )
    }

    /**
     * Patches a guest Bionic binary in-place (preserving `.orig` backup) and writes
     * `<name>.stubs` containing LR-preserving per-site trampolines that compute the
     * return VA via `adrp`/`add x17` and jump to [rtEntryAddr] without clobbering `x30`.
     *
     * [rtEntryAddr] and [pageAlign] MUST match `libcos_runtime.so --info` (`rt_entry`
     * and `pagesz`, e.g. 4096 on 4 KB devices or 16384 on 16 KB devices).
     */
    fun patchBinary(
        target: File,
        rtEntryAddr: Long = 0x20000013C0L,
        pageAlign: Long = 4096L
    ): PatchScanResult {
        val bytes = target.readBytes()
        val scan = scanBytes(target.absolutePath, bytes)
        if (!scan.validArm64Elf || scan.patchableFastPathSites == 0) return scan

        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = bb.getLong(32).toInt()
        val phentsize = bb.getShort(54).toInt() and 0xFFFF
        val phnum = bb.getShort(56).toInt() and 0xFFFF

        // Compute image end aligned to host page size (exact match with runtime/main.cc)
        var lo = Long.MAX_VALUE
        var hi = 0L
        for (i in 0 until phnum) {
            val off = phoff + i * phentsize
            if (off + 56 > bytes.size) break
            if (bb.getInt(off) == PT_LOAD) {
                val va = bb.getLong(off + 16)
                val msz = bb.getLong(off + 40)
                if (va < lo) lo = va
                if (va + msz > hi) hi = va + msz
            }
        }
        val effectiveAlign = if (pageAlign >= 4096L && (pageAlign and (pageAlign - 1L)) == 0L) pageAlign else 4096L
        lo = lo and (effectiveAlign - 1L).inv()
        hi = (hi + effectiveAlign - 1L) and (effectiveAlign - 1L).inv()
        val stubsVaBase = hi

        // Build .stubs file:
        //   [0..7]   = rtEntryAddr literal (64-bit absolute VA of rt_entry)
        //   [8..15]  = common trampoline:
        //                ldr x16, [pc, #-8]   (0x58FFFFD0)
        //                br  x16              (0xD61F0200)
        //   [16 + k*16] = per-site LR-preserving stub (16 bytes):
        //                adrp x17, page_delta(stub_va -> site_va + 4)
        //                add  x17, x17, #((site_va + 4) & 0xFFF)
        //                b    common (offset 8)
        //                nop
        val stubs = ByteArrayOutputStream()
        fun emitLong(v: Long) {
            val b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()
            stubs.write(b)
        }
        fun emitInt(v: Int) {
            val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
            stubs.write(b)
        }

        val commonOff = 8L
        emitLong(rtEntryAddr)
        emitInt(0x58FFFFD0.toInt()) // ldr x16, [pc, #-8]
        emitInt(0xD61F0200.toInt()) // br  x16

        var patchedCount = 0
        for (i in 0 until phnum) {
            val off = phoff + i * phentsize
            if (off + 56 > bytes.size) break
            if (bb.getInt(off) != PT_LOAD || (bb.getInt(off + 4) and PF_X) == 0) continue

            val fileOff = bb.getLong(off + 8).toInt()
            val vaBase = bb.getLong(off + 16)
            val fileSz = bb.getLong(off + 32).toInt()
            val end = minOf(fileOff + fileSz, bytes.size)

            var pos = fileOff
            while (pos + 4 <= end) {
                if (bb.getInt(pos) == INSN_SVC_0) {
                    val nr = findPrecedingMovX8(bb, fileOff, pos)
                    if (nr != null && nr in interceptedSyscalls) {
                        val siteVa = vaBase + (pos - fileOff)
                        val returnVa = siteVa + 4L
                        val stubOff = stubs.size().toLong()
                        val stubVa = stubsVaBase + stubOff
                        val bDelta = (stubVa - siteVa) / 4L
                        val pageDelta = (returnVa ushr 12) - (stubVa ushr 12)
                        val commonDelta = (commonOff - (stubOff + 8L)) / 4L
                        if (bDelta in -(1L shl 25) until (1L shl 25) &&
                            pageDelta in -(1L shl 20) until (1L shl 20) &&
                            commonDelta in -(1L shl 25) until (1L shl 25)
                        ) {
                            // Encode B <stubVa> (0x14000000 | imm26) — does NOT touch x30 (LR)
                            val bInsn = (0x14000000L or (bDelta and 0x03FFFFFFL)).toInt()
                            bb.putInt(pos, bInsn)

                            // Emit per-site stub: adrp x17, pageDelta; add x17, x17, #lo12; b common; nop
                            val immLo = pageDelta and 0x3L
                            val immHi = (pageDelta shr 2) and 0x7FFFFL
                            val adrpInsn = (0x90000000L or (immLo shl 29) or (immHi shl 5) or 17L).toInt()
                            val addInsn = (0x91000000L or ((returnVa and 0xFFFL) shl 10) or (17L shl 5) or 17L).toInt()
                            val bCommonInsn = (0x14000000L or (commonDelta and 0x03FFFFFFL)).toInt()

                            emitInt(adrpInsn)
                            emitInt(addInsn)
                            emitInt(bCommonInsn)
                            emitInt(0xD503201F.toInt()) // nop
                            patchedCount++
                        }
                    }
                }
                pos += 4
            }
        }

        val backup = File(target.parentFile, "${target.name}.orig")
        if (!backup.exists()) target.copyTo(backup)
        target.writeBytes(bytes)
        File(target.parentFile, "${target.name}.stubs").writeBytes(stubs.toByteArray())

        return scan.copy(patchedApplied = patchedCount)
    }

    /**
     * Looks up to 3 instructions before `svc #0` for `movz x8, #imm16` (or `mov w8, #imm16`).
     */
    private fun findPrecedingMovX8(bb: ByteBuffer, segStart: Int, svcPos: Int): Int? {
        for (step in 1..3) {
            val p = svcPos - step * 4
            if (p < segStart) break
            val w = bb.getInt(p)
            // movz x8, #imm16 (sf=1, opc=10, 100101, hw=00, imm16, Rd=8) => 0xD2800008
            // movz w8, #imm16 (sf=0) => 0x52800008
            if ((w and 0x7FE0001F) == 0x52800008) {
                return (w ushr 5) and 0xFFFF
            }
        }
        return null
    }
}
