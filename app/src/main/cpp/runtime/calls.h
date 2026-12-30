// Intercepted ARM64 Linux syscalls handled by cos_runtime (kept sorted!).
// Shared conceptually with BionicSyscallPatcher.kt and filter.cc.
#pragma once

#define COS_CALLS(X) \
    X(5) X(6) X(7) X(8) X(9) X(10) X(11) X(12) X(14) X(15) \
    X(17) X(29) X(34) X(35) X(36) X(37) X(38) X(39) X(40) X(41) \
    X(43) X(45) X(48) X(49) X(51) X(52) X(53) X(54) X(55) X(56) \
    X(78) X(79) X(80) X(90) X(91) X(129) X(130) X(131) X(134) X(135) \
    X(140) X(142) X(143) X(144) X(145) X(146) X(147) X(148) X(149) X(150) \
    X(151) X(152) X(158) X(159) X(160) X(161) X(162) X(167) X(172) X(173) \
    X(174) X(175) X(176) X(177) X(178) X(198) X(200) X(202) X(203) X(204) \
    X(205) X(206) X(207) X(208) X(209) X(211) X(212) X(221) X(222) X(276) \
    X(277) X(280) X(281) X(291) X(437) X(439)
