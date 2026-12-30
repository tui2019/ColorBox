// Native C++20 EROFS Image Unpacker for ColorOS 17 / Android 17 OTA Partitions
// Supports EROFS superblock (0xE0F5E1E2), compact (32B) & extended (64B) inodes,
// inline xattrs, FLAT_PLAIN, FLAT_INLINE, CHUNK_BASED, COMPRESSED_FULL (8B),
// and COMPRESSED_COMPACT (4B + 2B VLE with BIG_PCLUSTER + LZ4 ZERO_PADDING).
// Safely extracts directories, regular files, and symlinks into container rootfs
// with strict path-traversal prevention.
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#include <algorithm>
#include <string>
#include <unordered_set>
#include <vector>

namespace cos_bridge {

namespace {

constexpr uint32_t EROFS_SUPER_MAGIC_V1 = 0xE0F5E1E2u;
constexpr uint32_t EROFS_SUPER_OFFSET = 1024u;

constexpr uint16_t EROFS_INODE_FLAT_PLAIN = 0;
constexpr uint16_t EROFS_INODE_COMPRESSED_FULL = 1;
constexpr uint16_t EROFS_INODE_FLAT_INLINE = 2;
constexpr uint16_t EROFS_INODE_COMPRESSED_COMPACT = 3;
constexpr uint16_t EROFS_INODE_CHUNK_BASED = 4;

constexpr uint16_t Z_EROFS_ADVISE_COMPACTED_2B = 0x0001;
constexpr uint16_t Z_EROFS_ADVISE_BIG_PCLUSTER_1 = 0x0002;
constexpr uint16_t Z_EROFS_ADVISE_BIG_PCLUSTER_2 = 0x0004;
constexpr uint16_t Z_EROFS_ADVISE_INTERLACED_PCLUSTER = 0x0008;

constexpr uint8_t Z_EROFS_LCLUSTER_TYPE_PLAIN = 0;
constexpr uint8_t Z_EROFS_LCLUSTER_TYPE_HEAD1 = 1;
constexpr uint8_t Z_EROFS_LCLUSTER_TYPE_NONHEAD = 2;
constexpr uint8_t Z_EROFS_LCLUSTER_TYPE_HEAD2 = 3;
constexpr uint16_t Z_EROFS_LI_D0_CBLKCNT = 0x0800;

constexpr uint8_t EROFS_FT_REG_FILE = 1;
constexpr uint8_t EROFS_FT_DIR = 2;
constexpr uint8_t EROFS_FT_SYMLINK = 7;

static inline uint16_t rd16(const uint8_t* p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

static inline uint32_t rd32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

static inline uint64_t rd64(const uint8_t* p) {
    return static_cast<uint64_t>(rd32(p)) | (static_cast<uint64_t>(rd32(p + 4)) << 32);
}

static bool pread_all(int fd, uint64_t off, void* buf, size_t len) {
    uint8_t* out = static_cast<uint8_t*>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t n = pread(fd, out + done, len - done, static_cast<off_t>(off + done));
        if (n <= 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

static bool write_all(int fd, const void* buf, size_t len) {
    const uint8_t* p = static_cast<const uint8_t*>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t n = write(fd, p + done, len - done);
        if (n <= 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

// Raw LZ4 block decompressor with EROFS ZERO_PADDING support.
static size_t lz4_decompress_erofs(const uint8_t* src, size_t src_len,
                                   uint8_t* dst, size_t dst_cap,
                                   bool zero_padding) {
    size_t s = 0;
    if (zero_padding) {
        while (s < src_len && src[s] == 0) s++;
    }
    size_t d = 0;
    while (s < src_len && d < dst_cap) {
        uint8_t token = src[s++];
        size_t lit_len = token >> 4;
        if (lit_len == 15) {
            while (s < src_len) {
                uint8_t b = src[s++];
                lit_len += b;
                if (b != 255) break;
            }
        }
        if (lit_len > src_len - s) lit_len = src_len - s;
        size_t copy_lit = std::min(lit_len, dst_cap - d);
        if (copy_lit > 0) {
            memcpy(dst + d, src + s, copy_lit);
            d += copy_lit;
        }
        s += lit_len;
        if (s >= src_len || d >= dst_cap) break;
        if (s + 2 > src_len) break;
        uint16_t offset = static_cast<uint16_t>(src[s]) | (static_cast<uint16_t>(src[s + 1]) << 8);
        s += 2;
        if (offset == 0 || offset > d) break;
        size_t match_len = (token & 0x0Fu) + 4u;
        if ((token & 0x0Fu) == 15) {
            while (s < src_len) {
                uint8_t b = src[s++];
                match_len += b;
                if (b != 255) break;
            }
        }
        size_t start = d - offset;
        size_t end_d = std::min(d + match_len, dst_cap);
        for (size_t k = 0; d < end_d; ++k, ++d) {
            dst[d] = dst[start + k];
        }
    }
    return d;
}

struct ErofsInode {
    uint64_t nid = 0;
    uint64_t off = 0;
    uint32_t inode_size = 32;
    uint32_t xattr_size = 0;
    uint16_t layout = 0;
    uint16_t mode = 0;
    uint64_t size = 0;
    uint32_t raw_blkaddr = 0;
};

struct ErofsExtent {
    uint8_t type = 0;
    uint64_t la_start = 0;
    uint32_t pblk = 0;
    uint32_t pcluster_blks = 1;
};

struct ErofsContext {
    int fd = -1;
    uint64_t img_size = 0;
    uint32_t blksz = 4096;
    uint32_t blkszbits = 12;
    uint32_t meta_blkaddr = 0;
    uint16_t root_nid = 0;
    uint32_t feature_incompat = 0;
    bool zero_padding = true;

    std::string dest_root;
    int files_extracted = 0;
    int dirs_created = 0;
    int symlinks_created = 0;
    int errors = 0;
    std::unordered_set<uint64_t> visited_dirs;

    bool read_inode(uint64_t nid, ErofsInode& out) const {
        uint64_t off = static_cast<uint64_t>(meta_blkaddr) * blksz + nid * 32ull;
        if (off + 32 > img_size) return false;
        uint8_t hdr[64];
        size_t to_read = (off + 64 <= img_size) ? 64 : 32;
        if (!pread_all(fd, off, hdr, to_read)) return false;

        uint16_t i_format = rd16(hdr);
        uint16_t i_xattr_icount = rd16(hdr + 2);
        uint16_t ver = i_format & 1u;
        out.nid = nid;
        out.off = off;
        out.layout = (i_format >> 1) & 7u;
        out.xattr_size = (i_xattr_icount == 0) ? 0u : (12u + (static_cast<uint32_t>(i_xattr_icount) - 1u) * 4u);

        if (ver == 0) {
            out.inode_size = 32;
            out.mode = rd16(hdr + 4);
            out.size = rd32(hdr + 8);
            out.raw_blkaddr = rd32(hdr + 16);
        } else {
            if (to_read < 64) return false;
            out.inode_size = 64;
            out.mode = rd16(hdr + 4);
            out.size = rd64(hdr + 8);
            out.raw_blkaddr = rd32(hdr + 16);
        }
        return true;
    }

    bool read_inode_data(const ErofsInode& ino, std::vector<uint8_t>& out) const {
        out.clear();
        if (ino.size == 0) return true;
        // Guard against corrupt giant inodes (> 512 MB)
        if (ino.size > (512ull << 20)) return false;
        out.resize(static_cast<size_t>(ino.size));

        if (ino.layout == EROFS_INODE_FLAT_PLAIN) {
            uint64_t pos = static_cast<uint64_t>(ino.raw_blkaddr) * blksz;
            return pread_all(fd, pos, out.data(), out.size());
        }
        if (ino.layout == EROFS_INODE_FLAT_INLINE) {
            uint64_t full_bytes = (ino.size / blksz) * blksz;
            uint64_t tail_bytes = ino.size % blksz;
            if (full_bytes > 0) {
                uint64_t pos = static_cast<uint64_t>(ino.raw_blkaddr) * blksz;
                if (!pread_all(fd, pos, out.data(), static_cast<size_t>(full_bytes))) return false;
            }
            if (tail_bytes > 0) {
                uint64_t tail_off = ino.off + ino.inode_size + ino.xattr_size;
                if (!pread_all(fd, tail_off, out.data() + full_bytes, static_cast<size_t>(tail_bytes))) {
                    return false;
                }
            }
            return true;
        }
        if (ino.layout == EROFS_INODE_CHUNK_BASED) {
            uint16_t format = static_cast<uint16_t>(ino.raw_blkaddr & 0xFFFFu);
            uint32_t chunkbits = blkszbits + (format & 0x1Fu);
            uint64_t chunksize = 1ull << chunkbits;
            bool is_indexes = (format & 0x20u) != 0;
            uint64_t nchunks = (ino.size + chunksize - 1) / chunksize;
            uint64_t idx_off = ((ino.off + ino.inode_size + ino.xattr_size) + 7ull) & ~7ull;
            size_t entry_sz = is_indexes ? 8u : 4u;
            std::vector<uint8_t> table(static_cast<size_t>(nchunks) * entry_sz);
            if (!pread_all(fd, idx_off, table.data(), table.size())) return false;
            for (uint64_t c = 0; c < nchunks; ++c) {
                uint32_t blkaddr = is_indexes ? rd32(table.data() + c * 8 + 4) : rd32(table.data() + c * 4);
                uint64_t dst_off = c * chunksize;
                size_t to_copy = static_cast<size_t>(std::min<uint64_t>(chunksize, ino.size - dst_off));
                if (blkaddr == 0xFFFFFFFFu) {
                    memset(out.data() + dst_off, 0, to_copy);
                } else {
                    if (!pread_all(fd, static_cast<uint64_t>(blkaddr) * blksz, out.data() + dst_off, to_copy)) {
                        return false;
                    }
                }
            }
            return true;
        }
        if (ino.layout == EROFS_INODE_COMPRESSED_FULL || ino.layout == EROFS_INODE_COMPRESSED_COMPACT) {
            return read_compressed_inode(ino, out);
        }
        return false;
    }

    bool read_compressed_inode(const ErofsInode& ino, std::vector<uint8_t>& out) const {
        uint64_t mpos = ((ino.off + ino.inode_size + ino.xattr_size) + 7ull) & ~7ull;
        uint8_t mhdr[8];
        if (!pread_all(fd, mpos, mhdr, 8)) return false;

        uint16_t h_advise = rd16(mhdr + 4);
        uint8_t h_alg = mhdr[6];
        uint8_t h_cbits = mhdr[7] & 0x07u;
        uint32_t lclusterbits = blkszbits + h_cbits;
        uint64_t lclustersize = 1ull << lclusterbits;
        uint32_t lclustermask = static_cast<uint32_t>(lclustersize - 1);

        // Currently supports LZ4 (alg 0); bail cleanly if another algorithm is encountered
        if ((h_alg & 0x0Fu) != 0) return false;

        uint64_t total_idx = (ino.size + lclustersize - 1) / lclustersize;
        if (total_idx == 0) return true;

        std::vector<ErofsExtent> extents;
        extents.reserve(static_cast<size_t>(total_idx));

        uint64_t e_base = mpos + 8;
        bool big_pcluster = (h_advise & (Z_EROFS_ADVISE_BIG_PCLUSTER_1 | Z_EROFS_ADVISE_BIG_PCLUSTER_2)) != 0;
        bool interlaced_plain = (h_advise & Z_EROFS_ADVISE_INTERLACED_PCLUSTER) != 0;

        if (ino.layout == EROFS_INODE_COMPRESSED_FULL) {
            std::vector<uint8_t> idx_buf(static_cast<size_t>(total_idx) * 8);
            if (!pread_all(fd, e_base, idx_buf.data(), idx_buf.size())) return false;

            std::vector<uint8_t> types(total_idx);
            std::vector<uint16_t> vals(total_idx);
            std::vector<uint32_t> blkaddrs(total_idx);
            for (uint64_t i = 0; i < total_idx; ++i) {
                const uint8_t* e = idx_buf.data() + i * 8;
                uint16_t advise = rd16(e);
                types[i] = static_cast<uint8_t>(advise & 3u);
                if (types[i] == Z_EROFS_LCLUSTER_TYPE_NONHEAD) {
                    vals[i] = rd16(e + 4); // delta[0]
                } else {
                    vals[i] = rd16(e + 2); // clusterofs
                    blkaddrs[i] = rd32(e + 4);
                }
            }
            for (uint64_t i = 0; i < total_idx; ++i) {
                if (types[i] == Z_EROFS_LCLUSTER_TYPE_NONHEAD) continue;
                uint32_t cblks = 1;
                if (big_pcluster && i + 1 < total_idx &&
                    types[i + 1] == Z_EROFS_LCLUSTER_TYPE_NONHEAD &&
                    (vals[i + 1] & Z_EROFS_LI_D0_CBLKCNT)) {
                    cblks = vals[i + 1] & 0x07FFu;
                    if (cblks == 0) cblks = 1;
                }
                ErofsExtent ex{};
                ex.type = types[i];
                ex.la_start = i * lclustersize + (vals[i] & lclustermask);
                ex.pblk = blkaddrs[i];
                ex.pcluster_blks = cblks;
                extents.push_back(ex);
            }
        } else {
            // COMPRESSED_COMPACT (4B and optional 2B packs)
            bool use_2b = (h_advise & Z_EROFS_ADVISE_COMPACTED_2B) != 0 && lclusterbits <= 12;
            uint64_t compact_4b_init_bytes = use_2b ? ((32ull - (e_base & 31ull)) & 31ull) : 0ull;
            uint64_t n_init = compact_4b_init_bytes / 4ull; // 2 lclusters per 8-byte 4B pack
            uint64_t n_2b = 0;
            uint64_t n_tail = 0;
            if (!use_2b || total_idx <= n_init) {
                n_init = total_idx;
            } else {
                uint64_t rem = total_idx - n_init;
                n_2b = (rem / 16ull) * 16ull;
                n_tail = rem - n_2b;
            }

            uint64_t bytes_init = ((n_init + 1) / 2) * 8ull;
            uint64_t bytes_2b = (n_2b / 16ull) * 32ull;
            uint64_t bytes_tail = ((n_tail + 1) / 2) * 8ull;
            size_t total_bytes = static_cast<size_t>(bytes_init + bytes_2b + bytes_tail);

            std::vector<uint8_t> packed(total_bytes);
            if (!pread_all(fd, e_base, packed.data(), packed.size())) return false;

            std::vector<uint8_t> types(total_idx);
            std::vector<uint16_t> vals(total_idx);
            std::vector<bool> is_pack_start(total_idx, false);
            std::vector<uint32_t> pack_blkaddr(total_idx, 0);

            uint32_t lobits_4b = std::max(lclusterbits, 12u);
            uint16_t lomask_4b = static_cast<uint16_t>((1u << lobits_4b) - 1u);
            auto decode_4b_range = [&](uint64_t start_idx, uint64_t count, size_t byte_off) {
                uint64_t packs = (count + 1) / 2;
                for (uint64_t p = 0; p < packs; ++p) {
                    const uint8_t* ptr = packed.data() + byte_off + p * 8;
                    uint32_t blk = rd32(ptr + 4);
                    for (uint64_t k = 0; k < 2; ++k) {
                        uint64_t idx = start_idx + p * 2 + k;
                        if (idx >= start_idx + count) break;
                        uint16_t lo = rd16(ptr + k * 2);
                        types[idx] = static_cast<uint8_t>((lo >> lobits_4b) & 3u);
                        vals[idx] = static_cast<uint16_t>(lo & lomask_4b);
                        if (k == 0) {
                            is_pack_start[idx] = true;
                            pack_blkaddr[idx] = blk;
                        }
                    }
                }
            };

            decode_4b_range(0, n_init, 0);

            size_t off_2b = static_cast<size_t>(bytes_init);
            uint64_t packs_2b = n_2b / 16ull;
            for (uint64_t p = 0; p < packs_2b; ++p) {
                const uint8_t* ptr = packed.data() + off_2b + p * 32;
                uint32_t blk = rd32(ptr + 28);
                for (uint64_t k = 0; k < 16; ++k) {
                    uint64_t idx = n_init + p * 16 + k;
                    uint32_t bitpos = static_cast<uint32_t>(k * 14);
                    uint32_t bidx = bitpos >> 3;
                    uint32_t bshift = bitpos & 7u;
                    uint32_t w = static_cast<uint32_t>(ptr[bidx]) |
                                 (static_cast<uint32_t>(ptr[bidx + 1]) << 8) |
                                 ((bidx + 2 < 28) ? (static_cast<uint32_t>(ptr[bidx + 2]) << 16) : 0u);
                    uint16_t lo = static_cast<uint16_t>((w >> bshift) & 0x3FFFu);
                    types[idx] = static_cast<uint8_t>((lo >> 12) & 3u);
                    vals[idx] = static_cast<uint16_t>(lo & 0x0FFFu);
                    if (k == 0) {
                        is_pack_start[idx] = true;
                        pack_blkaddr[idx] = blk;
                    }
                }
            }

            if (n_tail > 0) {
                decode_4b_range(n_init + n_2b, n_tail, static_cast<size_t>(bytes_init + bytes_2b));
            }

            // Exact match with Linux fs/erofs/zmap.c (z_erofs_load_compact_lcluster):
            // Compute each HEAD's physical block directly from its pack's base blkaddr,
            // including cross-pack BIG_PCLUSTER CBLKCNT entries at pack offset 0.
            uint64_t pack_start = 0;
            uint32_t cur_pack_blk = 0;
            for (uint64_t i = 0; i < total_idx; ++i) {
                if (is_pack_start[i]) {
                    pack_start = i;
                    cur_pack_blk = pack_blkaddr[i];
                }
                if (types[i] == Z_EROFS_LCLUSTER_TYPE_NONHEAD) continue;

                uint32_t cblks = 1;
                if (big_pcluster && i + 1 < total_idx &&
                    types[i + 1] == Z_EROFS_LCLUSTER_TYPE_NONHEAD &&
                    (vals[i + 1] & Z_EROFS_LI_D0_CBLKCNT)) {
                    cblks = vals[i + 1] & 0x07FFu;
                    if (cblks == 0) cblks = 1;
                }

                uint32_t nblk = 0;
                if (!big_pcluster) {
                    nblk = 1;
                    for (uint64_t k = pack_start; k < i; ++k) {
                        if (types[k] != Z_EROFS_LCLUSTER_TYPE_NONHEAD) {
                            ++nblk;
                        }
                    }
                } else {
                    int64_t k = static_cast<int64_t>(i - pack_start);
                    while (k > 0) {
                        --k;
                        uint64_t idx = pack_start + static_cast<uint64_t>(k);
                        if (types[idx] == Z_EROFS_LCLUSTER_TYPE_NONHEAD) {
                            if (vals[idx] & Z_EROFS_LI_D0_CBLKCNT) {
                                --k; // skip paired HEAD (if inside this pack)
                                nblk += vals[idx] & 0x07FFu;
                                continue;
                            }
                            if (vals[idx] > 1) {
                                k -= static_cast<int64_t>(vals[idx]) - 2;
                            }
                            continue;
                        }
                        ++nblk;
                    }
                }

                ErofsExtent ex{};
                ex.type = types[i];
                ex.la_start = i * lclustersize + (vals[i] & lclustermask);
                ex.pblk = cur_pack_blk + nblk;
                ex.pcluster_blks = big_pcluster ? cblks : 1u;
                extents.push_back(ex);
            }
        }

        std::vector<uint8_t> comp_buf;
        for (size_t e = 0; e < extents.size(); ++e) {
            const auto& ex = extents[e];
            uint64_t la_start = ex.la_start;
            if (la_start >= ino.size) break;
            uint64_t la_end = (e + 1 < extents.size())
                                  ? std::min<uint64_t>(extents[e + 1].la_start, ino.size)
                                  : ino.size;
            if (la_end <= la_start) continue;
            size_t out_len = static_cast<size_t>(la_end - la_start);
            uint64_t p_off = static_cast<uint64_t>(ex.pblk) * blksz;
            size_t p_bytes = static_cast<size_t>(ex.pcluster_blks) * blksz;

            if (ex.type == Z_EROFS_LCLUSTER_TYPE_PLAIN) {
                if (out_len > p_bytes) return false;
                if (interlaced_plain && (la_start & (blksz - 1)) != 0) {
                    size_t head_len = std::min<size_t>(blksz - static_cast<size_t>(la_start & (blksz - 1)), out_len);
                    size_t tail_len = out_len - head_len;
                    if (!pread_all(fd, p_off + p_bytes - head_len, out.data() + la_start, head_len)) return false;
                    if (tail_len > 0 && !pread_all(fd, p_off, out.data() + la_start + head_len, tail_len)) return false;
                } else {
                    if (!pread_all(fd, p_off, out.data() + la_start, out_len)) return false;
                }
            } else {
                comp_buf.resize(p_bytes);
                if (!pread_all(fd, p_off, comp_buf.data(), p_bytes)) return false;
                size_t got = lz4_decompress_erofs(
                    comp_buf.data(), comp_buf.size(),
                    out.data() + la_start, out_len,
                    zero_padding);
                if (got < out_len) {
                    // Retry without zero_padding skip in case block started with literal 0
                    size_t got2 = lz4_decompress_erofs(
                        comp_buf.data(), comp_buf.size(),
                        out.data() + la_start, out_len,
                        false);
                    if (got2 < out_len) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    static bool is_safe_component(const std::string& name) {
        if (name.empty() || name == "." || name == "..") return false;
        if (name.find('/') != std::string::npos || name.find('\0') != std::string::npos) return false;
        return true;
    }

    static void ensure_dir(const std::string& path) {
        mkdir(path.c_str(), 0755);
    }

    void unpack_dir(uint64_t nid, const std::string& rel_dir, int depth) {
        if (depth > 48) return;
        if (!visited_dirs.insert(nid).second) return;

        ErofsInode dir_ino{};
        if (!read_inode(nid, dir_ino)) {
            errors++;
            return;
        }
        std::vector<uint8_t> data;
        if (!read_inode_data(dir_ino, data)) {
            errors++;
            return;
        }

        std::string host_dir = rel_dir.empty() ? dest_root : (dest_root + "/" + rel_dir);
        ensure_dir(host_dir);
        dirs_created++;

        size_t pos = 0;
        while (pos < data.size()) {
            size_t blk_len = std::min<size_t>(blksz, data.size() - pos);
            if (blk_len < 12) break;
            const uint8_t* blk = data.data() + pos;
            uint16_t first_nameoff = rd16(blk + 8);
            if (first_nameoff < 12 || first_nameoff > blk_len) {
                pos += blksz;
                continue;
            }
            size_t ndirents = first_nameoff / 12;
            for (size_t k = 0; k < ndirents; ++k) {
                const uint8_t* de = blk + k * 12;
                uint64_t cnid = rd64(de);
                uint16_t nameoff = rd16(de + 8);
                uint8_t ftype = de[10];
                uint16_t next_off = (k + 1 < ndirents) ? rd16(blk + (k + 1) * 12 + 8) : static_cast<uint16_t>(blk_len);
                if (nameoff >= blk_len || next_off > blk_len || next_off <= nameoff) continue;

                size_t namelen = next_off - nameoff;
                while (namelen > 0 && blk[nameoff + namelen - 1] == '\0') namelen--;
                std::string name(reinterpret_cast<const char*>(blk + nameoff), namelen);
                if (!is_safe_component(name)) continue;

                std::string child_rel = rel_dir.empty() ? name : (rel_dir + "/" + name);
                std::string child_host = dest_root + "/" + child_rel;

                if (ftype == EROFS_FT_DIR) {
                    unpack_dir(cnid, child_rel, depth + 1);
                } else if (ftype == EROFS_FT_SYMLINK) {
                    ErofsInode sym{};
                    std::vector<uint8_t> target;
                    if (read_inode(cnid, sym) && read_inode_data(sym, target) && !target.empty()) {
                        std::string tgt(reinterpret_cast<const char*>(target.data()), target.size());
                        unlink(child_host.c_str());
                        if (symlink(tgt.c_str(), child_host.c_str()) == 0) {
                            symlinks_created++;
                        }
                    }
                } else if (ftype == EROFS_FT_REG_FILE) {
                    ErofsInode fino{};
                    std::vector<uint8_t> fdata;
                    if (read_inode(cnid, fino) && read_inode_data(fino, fdata)) {
                        unlink(child_host.c_str());
                        mode_t perm = static_cast<mode_t>(fino.mode & 0777u);
                        if ((perm & 0600u) == 0) perm |= 0644u;
                        int out_fd = open(child_host.c_str(), O_WRONLY | O_CREAT | O_TRUNC, perm);
                        if (out_fd >= 0) {
                            bool ok = fdata.empty() || write_all(out_fd, fdata.data(), fdata.size());
                            close(out_fd);
                            chmod(child_host.c_str(), perm | 0600u); // Keep owner rw so patcher can patch ELF
                            if (ok) {
                                files_extracted++;
                            } else {
                                errors++;
                            }
                        } else {
                            errors++;
                        }
                    } else {
                        errors++;
                    }
                }
            }
            pos += blksz;
        }
    }
};

} // namespace

struct ErofsUnpackReport {
    bool ok = false;
    int files = 0;
    int dirs = 0;
    int symlinks = 0;
    int errors = 0;
    std::string message;
};

ErofsUnpackReport unpack_erofs_image(const char* img_path, const char* dest_dir) {
    ErofsUnpackReport rep{};
    if (!img_path || !dest_dir) {
        rep.message = "Invalid arguments";
        return rep;
    }

    int fd = open(img_path, O_RDONLY);
    if (fd < 0) {
        rep.message = std::string("open failed: ") + strerror(errno);
        return rep;
    }

    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size < 4096) {
        close(fd);
        rep.message = "Image too small or unreadable";
        return rep;
    }

    uint8_t sb[128];
    if (!pread_all(fd, EROFS_SUPER_OFFSET, sb, sizeof(sb))) {
        close(fd);
        rep.message = "Failed to read superblock";
        return rep;
    }

    uint32_t magic = rd32(sb);
    if (magic != EROFS_SUPER_MAGIC_V1) {
        uint8_t ext_sb[4];
        bool is_ext4 = pread_all(fd, 1080, ext_sb, 2) && rd16(ext_sb) == 0xEF53u;
        close(fd);
        rep.message = is_ext4 ? "EXT4 image detected (non-EROFS)" : "Not an EROFS image";
        return rep;
    }

    ErofsContext ctx{};
    ctx.fd = fd;
    ctx.img_size = static_cast<uint64_t>(st.st_size);
    ctx.blkszbits = sb[12];
    if (ctx.blkszbits < 9 || ctx.blkszbits > 16) ctx.blkszbits = 12;
    ctx.blksz = 1u << ctx.blkszbits;
    ctx.root_nid = rd16(sb + 14);
    ctx.meta_blkaddr = rd32(sb + 40);
    ctx.feature_incompat = rd32(sb + 80);
    ctx.zero_padding = (ctx.feature_incompat & 1u) != 0;
    ctx.dest_root = dest_dir;

    mkdir(dest_dir, 0755);
    ctx.unpack_dir(ctx.root_nid, "", 0);
    close(fd);

    rep.ok = (ctx.files_extracted > 0 || ctx.dirs_created > 0);
    rep.files = ctx.files_extracted;
    rep.dirs = ctx.dirs_created;
    rep.symlinks = ctx.symlinks_created;
    rep.errors = ctx.errors;
    char buf[256];
    snprintf(buf, sizeof(buf), "EROFS unpacked: %d files, %d dirs, %d symlinks (%d errors)",
             rep.files, rep.dirs, rep.symlinks, rep.errors);
    rep.message = buf;
    return rep;
}

} // namespace cos_bridge
