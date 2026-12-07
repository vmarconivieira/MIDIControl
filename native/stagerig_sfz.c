/*
 * P61x Console — Pure-C11 SFZ v1/v2 & Disk-Streaming Synthesizer Core
 * Supports .sfz (WAV/FLAC/OGG via dr_wav/dr_flac/stb_vorbis) and single-sample melodic audio.
 * Lock-free audio render thread + dedicated background disk-streaming reader thread.
 */
#ifndef STAGERIG_SFZ_C
#define STAGERIG_SFZ_C

#include <ctype.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#include <windows.h>
#else
#include <pthread.h>
#include <unistd.h>
#endif

#define DR_WAV_IMPLEMENTATION
#include "third_party/dr_wav.h"

#define DR_FLAC_IMPLEMENTATION
#include "third_party/dr_flac.h"

#define STB_VORBIS_NO_PUSHDATA_API
#include "third_party/stb_vorbis.c"

#define SFZ_HANDLE_BASE         10000
#define SFZ_MAX_INSTS           16
#define SFZ_MAX_VOICES          64
#define SFZ_STREAM_SLOTS        32
#define SFZ_RING_FRAMES         32768
#define SFZ_PRELOAD_FRAMES_HI   12288
#define SFZ_PRELOAD_FRAMES_LO   4096
#define SFZ_SHORT_LIMIT_FRAMES  98304
#define SFZ_PRELOAD_BUDGET_BYTES (140ULL * 1024ULL * 1024ULL)
#define SFZ_MAX_CCS             141
#define SFZ_ZONES               8

enum {
    SFZ_FMT_WAV = 1,
    SFZ_FMT_FLAC = 2,
    SFZ_FMT_OGG = 3
};

enum {
    SFZ_TRIG_ATTACK = 0,
    SFZ_TRIG_RELEASE = 1
};

enum {
    SFZ_LOOP_NONE = 0,
    SFZ_LOOP_ONESHOT = 1,
    SFZ_LOOP_CONT = 2,
    SFZ_LOOP_SUSTAIN = 3
};

enum {
    SFZ_ENV_ATK = 0,
    SFZ_ENV_HOLD = 1,
    SFZ_ENV_DEC = 2,
    SFZ_ENV_SUS = 3,
    SFZ_ENV_REL = 4,
    SFZ_ENV_DONE = 5
};

typedef struct {
    char *path;
    int fmt;
    uint32_t sample_rate;
    uint32_t channels;
    uint64_t total_frames;
    float *preload_lr;       /* interleaved L/R float32 */
    uint32_t preload_frames;
    int fully_resident;
    int has_loop;
    int prefer_loop_resident;
    uint64_t loop_start;
    uint64_t loop_end;
} SfzSampleAsset;

typedef struct {
    int sample_idx;
    int lokey;
    int hikey;
    int lovel;
    int hivel;
    int xfin_lovel;
    int xfin_hivel;
    int xfout_lovel;
    int xfout_hivel;
    int pitch_keycenter;
    int pitch_keytrack;      /* 0..100 (default 100) */
    int transpose;
    int tune_cents;
    int trigger;             /* SFZ_TRIG_* */
    int sw_lokey;
    int sw_hikey;
    int sw_last;             /* -1 = unused */
    int seq_length;          /* 1 = default */
    int seq_position;        /* 1..seq_length */
    int group_id;
    int off_by;
    int loop_mode;           /* -1 = auto from sample */
    int64_t loop_start;
    int64_t loop_end;
    uint32_t offset;
    uint32_t offset_random;
    float volume_db;
    float pan;               /* -100..+100 */
    float amp_veltrack;      /* default 100.0 */
    float ampeg_attack;
    float ampeg_hold;
    float ampeg_decay;
    float ampeg_sustain;     /* 0..100 */
    float ampeg_release;
    float ampeg_release_cc64;
    int locc_num[4];
    int locc_val[4];
    int hicc_val[4];
    int locc_count;
} SfzRegion;

typedef struct {
    int used;
    int handle;
    char path[1024];
    SfzSampleAsset *samples;
    int sample_count;
    int sample_cap;
    SfzRegion *regions;
    int region_count;
    int region_cap;
    int cc_init[SFZ_MAX_CCS];
    int sw_lokey;
    int sw_hikey;
    int sw_default;
    uint64_t preload_bytes;
} SfzInstrument;

typedef struct {
    int in_use;
    volatile int active;
    volatile uint32_t gen;
    char path[1024];
    int fmt;
    uint32_t channels;
    uint64_t total_frames;
    uint64_t read_cursor_file; /* owned by streamer thread */
    volatile uint64_t write_pos;
    volatile uint64_t read_pos;
    volatile int eof;
    float ring_lr[SFZ_RING_FRAMES * 2];
    drwav wav;
    drflac *flac;
    stb_vorbis *vorbis;
    int decoder_open;
    int decoder_mode;        /* 0=none, 1=wav, 2=flac, 3=vorbis */
} SfzStreamSlot;

typedef struct {
    int active;
    int zone_idx;
    int slot_idx;            /* patch-remain zone slot 0/1 */
    int inst_handle;
    int region_idx;
    int sample_idx;
    int note;
    int sustained;           /* released by note_off while CC64 >= 64 */
    int off_by;
    uint64_t started_seq;

    double pos_src;          /* cursor in source frames */
    double phase_inc_base;   /* (src_sr / target_sr) * pitch_ratio */
    double bend_ratio;

    float gain_l;
    float gain_r;
    int env_stage;
    double env_val;
    double env_timer;
    float atk_sec;
    float hold_sec;
    float dec_sec;
    float sus_level;
    float rel_sec;
    float rel_start_val;

    int loop_mode;
    uint64_t loop_start;
    uint64_t loop_end;

    int stream_slot;         /* -1 if reading strictly from preload */
    uint32_t stream_gen;
} SfzVoice;

typedef struct {
    SfzInstrument insts[SFZ_MAX_INSTS];
    SfzVoice voices[SFZ_MAX_VOICES];
    SfzStreamSlot streams[SFZ_STREAM_SLOTS];

    int zone_slot_inst[SFZ_ZONES][2];
    int zone_cc[SFZ_ZONES][SFZ_MAX_CCS];
    int zone_sw_key[SFZ_ZONES];
    uint32_t zone_rr_ctr[SFZ_ZONES];
    uint8_t zone_held_vel[SFZ_ZONES][128];

    float target_sr;
    uint64_t voice_seq;
    uint64_t underruns;
    uint32_t rng_state;

    int thread_running;
    int thread_stop;
#ifdef _WIN32
    CRITICAL_SECTION io_lock;
    CRITICAL_SECTION state_lock;
    CRITICAL_SECTION rt_lock;
    HANDLE worker_thread;
    HANDLE wake_event;
#else
    pthread_mutex_t io_lock;
    pthread_mutex_t state_lock;
    pthread_mutex_t rt_lock;
    pthread_t worker_thread;
    pthread_cond_t wake_cond;
#endif
} SfzEngine;

/* ----------------- Cross-platform UTF-8 file helpers ----------------- */
static FILE *sfz_fopen(const char *path, const char *mode) {
    if (!path || !mode) return NULL;
#ifdef _WIN32
    int wlen = MultiByteToWideChar(CP_UTF8, 0, path, -1, NULL, 0);
    int mlen = MultiByteToWideChar(CP_UTF8, 0, mode, -1, NULL, 0);
    if (wlen > 0 && mlen > 0) {
        wchar_t *wp = (wchar_t *)malloc((size_t)wlen * sizeof(wchar_t));
        wchar_t *wm = (wchar_t *)malloc((size_t)mlen * sizeof(wchar_t));
        if (wp && wm) {
            MultiByteToWideChar(CP_UTF8, 0, path, -1, wp, wlen);
            MultiByteToWideChar(CP_UTF8, 0, mode, -1, wm, mlen);
            FILE *fp = _wfopen(wp, wm);
            free(wp);
            free(wm);
            if (fp) return fp;
        } else {
            free(wp);
            free(wm);
        }
    }
#endif
    return fopen(path, mode);
}

static size_t sfz_dr_read(void *pUserData, void *pBufferOut, size_t bytesToRead) {
    return fread(pBufferOut, 1, bytesToRead, (FILE *)pUserData);
}

static drwav_bool32 sfz_wav_seek(void *pUserData, int offset, drwav_seek_origin origin) {
    int whence = (origin == DRWAV_SEEK_CUR) ? SEEK_CUR : ((origin == DRWAV_SEEK_END) ? SEEK_END : SEEK_SET);
    return fseek((FILE *)pUserData, offset, whence) == 0 ? DRWAV_TRUE : DRWAV_FALSE;
}

static drwav_bool32 sfz_wav_tell(void *pUserData, drwav_int64 *pCursor) {
    long p = ftell((FILE *)pUserData);
    if (p < 0) return DRWAV_FALSE;
    *pCursor = (drwav_int64)p;
    return DRWAV_TRUE;
}

static drflac_bool32 sfz_flac_seek(void *pUserData, int offset, drflac_seek_origin origin) {
    int whence = (origin == DRFLAC_SEEK_CUR) ? SEEK_CUR : SEEK_SET;
    return fseek((FILE *)pUserData, offset, whence) == 0 ? DRFLAC_TRUE : DRFLAC_FALSE;
}

static drflac_bool32 sfz_flac_tell(void *pUserData, drflac_int64 *pCursor) {
    long p = ftell((FILE *)pUserData);
    if (p < 0) return DRFLAC_FALSE;
    *pCursor = (drflac_int64)p;
    return DRFLAC_TRUE;
}

static int sfz_detect_fmt(const char *path) {
    if (!path) return 0;
    const char *dot = strrchr(path, '.');
    if (!dot) return 0;
    if (tolower((unsigned char)dot[1]) == 'w' && tolower((unsigned char)dot[2]) == 'a' && tolower((unsigned char)dot[3]) == 'v' && dot[4] == '\0') return SFZ_FMT_WAV;
    if (tolower((unsigned char)dot[1]) == 'f' && tolower((unsigned char)dot[2]) == 'l' && tolower((unsigned char)dot[3]) == 'a' && tolower((unsigned char)dot[4]) == 'c' && dot[5] == '\0') return SFZ_FMT_FLAC;
    if (tolower((unsigned char)dot[1]) == 'o' && tolower((unsigned char)dot[2]) == 'g' && tolower((unsigned char)dot[3]) == 'g' && dot[4] == '\0') return SFZ_FMT_OGG;
    return 0;
}

static int sfz_str_ends_ci(const char *s, const char *suf) {
    if (!s || !suf) return 0;
    size_t ls = strlen(s), lq = strlen(suf);
    if (ls < lq) return 0;
    const char *p = s + (ls - lq);
    for (size_t i = 0; i < lq; i++) {
        if (tolower((unsigned char)p[i]) != tolower((unsigned char)suf[i])) return 0;
    }
    return 1;
}

static void sfz_path_dirname(const char *path, char *out, size_t out_sz) {
    snprintf(out, out_sz, "%s", path ? path : "");
    size_t len = strlen(out);
    while (len > 0 && out[len - 1] != '/' && out[len - 1] != '\\') len--;
    if (len > 0) out[len - 1] = '\0';
    else snprintf(out, out_sz, ".");
}

static void sfz_join_path(const char *dir, const char *rel, char *out, size_t out_sz) {
    if (!rel || !rel[0]) {
        snprintf(out, out_sz, "%s", dir ? dir : "");
        return;
    }
    if (rel[0] == '/' || (isalpha((unsigned char)rel[0]) && rel[1] == ':')) {
        snprintf(out, out_sz, "%s", rel);
    } else if (dir && dir[0]) {
        snprintf(out, out_sz, "%s/%s", dir, rel);
    } else {
        snprintf(out, out_sz, "%s", rel);
    }
    for (size_t i = 0; out[i]; i++) {
        if (out[i] == '\\') out[i] = '/';
    }
}

static void sfz_interleave_to_stereo(const float *src, float *dst, uint32_t frames, uint32_t ch) {
    if (ch == 1) {
        for (uint32_t i = 0; i < frames; i++) {
            dst[i * 2] = src[i];
            dst[i * 2 + 1] = src[i];
        }
    } else if (ch == 2) {
        memcpy(dst, src, (size_t)frames * 2 * sizeof(float));
    } else {
        for (uint32_t i = 0; i < frames; i++) {
            dst[i * 2] = src[i * ch];
            dst[i * 2 + 1] = src[i * ch + 1];
        }
    }
}

/* ----------------- Sync / Thread Helpers ----------------- */
static void sfz_io_lock(SfzEngine *eng) {
#ifdef _WIN32
    EnterCriticalSection(&eng->io_lock);
#else
    pthread_mutex_lock(&eng->io_lock);
#endif
}

static void sfz_io_unlock(SfzEngine *eng) {
#ifdef _WIN32
    LeaveCriticalSection(&eng->io_lock);
#else
    pthread_mutex_unlock(&eng->io_lock);
#endif
}

static void sfz_state_lock(SfzEngine *eng) {
#ifdef _WIN32
    EnterCriticalSection(&eng->state_lock);
#else
    pthread_mutex_lock(&eng->state_lock);
#endif
}

static void sfz_state_unlock(SfzEngine *eng) {
#ifdef _WIN32
    LeaveCriticalSection(&eng->state_lock);
#else
    pthread_mutex_unlock(&eng->state_lock);
#endif
}

static int sfz_rt_trylock(SfzEngine *eng) {
#ifdef _WIN32
    return TryEnterCriticalSection(&eng->rt_lock) ? 0 : -1;
#else
    return pthread_mutex_trylock(&eng->rt_lock);
#endif
}

static void sfz_rt_lock(SfzEngine *eng) {
#ifdef _WIN32
    EnterCriticalSection(&eng->rt_lock);
#else
    pthread_mutex_lock(&eng->rt_lock);
#endif
}

static void sfz_rt_unlock(SfzEngine *eng) {
#ifdef _WIN32
    LeaveCriticalSection(&eng->rt_lock);
#else
    pthread_mutex_unlock(&eng->rt_lock);
#endif
}

static void sfz_wake_worker(SfzEngine *eng) {
#ifdef _WIN32
    if (eng->wake_event) SetEvent(eng->wake_event);
#else
    pthread_cond_signal(&eng->wake_cond);
#endif
}

/* ----------------- Preload Decoder & Stream Opening ----------------- */
static int sfz_load_sample_metadata(const char *path, SfzSampleAsset *out, uint32_t preload_target) {
    int pref_loop = out->prefer_loop_resident;
    memset(out, 0, sizeof(*out));
    out->prefer_loop_resident = pref_loop;
    int fmt = sfz_detect_fmt(path);
    if (!fmt) return -1;
    out->fmt = fmt;

    if (fmt == SFZ_FMT_WAV) {
        FILE *fp = sfz_fopen(path, "rb");
        if (!fp) return -1;
        drwav w;
        if (!drwav_init_with_metadata(&w, sfz_dr_read, sfz_wav_seek, sfz_wav_tell, fp, 0, NULL)) {
            fclose(fp);
            return -1;
        }
        out->sample_rate = w.sampleRate > 0 ? w.sampleRate : 44100;
        out->channels = w.channels > 0 ? w.channels : 2;
        out->total_frames = w.totalPCMFrameCount;
        for (drwav_uint32 mi = 0; mi < w.metadataCount && w.pMetadata; mi++) {
            if (w.pMetadata[mi].type == drwav_metadata_type_smpl && w.pMetadata[mi].data.smpl.sampleLoopCount > 0 && w.pMetadata[mi].data.smpl.pLoops) {
                out->has_loop = 1;
                out->loop_start = w.pMetadata[mi].data.smpl.pLoops[0].firstSampleOffset;
                out->loop_end = w.pMetadata[mi].data.smpl.pLoops[0].lastSampleOffset;
                if (out->loop_end <= out->loop_start || out->loop_end > out->total_frames) {
                    out->has_loop = 0;
                }
                break;
            }
        }
        uint64_t short_lim = out->prefer_loop_resident ? 262144ULL : SFZ_SHORT_LIMIT_FRAMES;
        uint64_t want = (out->total_frames <= short_lim) ? out->total_frames : preload_target;
        if (want > out->total_frames) want = out->total_frames;
        if (want == 0) want = 1;
        float *tmp = (float *)calloc((size_t)want * out->channels, sizeof(float));
        float *lr = (float *)calloc((size_t)want * 2, sizeof(float));
        if (tmp && lr) {
            drwav_uint64 got = drwav_read_pcm_frames_f32(&w, want, tmp);
            sfz_interleave_to_stereo(tmp, lr, (uint32_t)got, out->channels);
            out->preload_lr = lr;
            out->preload_frames = (uint32_t)got;
            out->fully_resident = (out->total_frames <= want);
        } else {
            free(lr);
        }
        free(tmp);
        drwav_uninit(&w);
        fclose(fp);
    } else if (fmt == SFZ_FMT_FLAC) {
        FILE *fp = sfz_fopen(path, "rb");
        if (!fp) return -1;
        drflac *fl = drflac_open(sfz_dr_read, sfz_flac_seek, sfz_flac_tell, fp, NULL);
        if (!fl) {
            fclose(fp);
            return -1;
        }
        out->sample_rate = fl->sampleRate > 0 ? fl->sampleRate : 44100;
        out->channels = fl->channels > 0 ? fl->channels : 2;
        out->total_frames = fl->totalPCMFrameCount;
        uint64_t short_lim = out->prefer_loop_resident ? 262144ULL : SFZ_SHORT_LIMIT_FRAMES;
        uint64_t want = (out->total_frames <= short_lim) ? out->total_frames : preload_target;
        if (want > out->total_frames && out->total_frames > 0) want = out->total_frames;
        if (want == 0) want = preload_target;
        float *tmp = (float *)calloc((size_t)want * out->channels, sizeof(float));
        float *lr = (float *)calloc((size_t)want * 2, sizeof(float));
        if (tmp && lr) {
            drflac_uint64 got = drflac_read_pcm_frames_f32(fl, want, tmp);
            sfz_interleave_to_stereo(tmp, lr, (uint32_t)got, out->channels);
            out->preload_lr = lr;
            out->preload_frames = (uint32_t)got;
            out->fully_resident = (got < want) || (out->total_frames > 0 && got >= out->total_frames);
            if (out->fully_resident) out->total_frames = got;
        } else {
            free(lr);
        }
        free(tmp);
        drflac_close(fl);
        fclose(fp);
    } else {
        FILE *fp = sfz_fopen(path, "rb");
        if (!fp) return -1;
        int err = 0;
        stb_vorbis *vb = stb_vorbis_open_file(fp, 1, &err, NULL);
        if (!vb) {
            fclose(fp);
            return -1;
        }
        stb_vorbis_info vi = stb_vorbis_get_info(vb);
        unsigned int total = stb_vorbis_stream_length_in_samples(vb);
        out->sample_rate = vi.sample_rate > 0 ? (uint32_t)vi.sample_rate : 44100;
        out->channels = vi.channels > 0 ? (uint32_t)vi.channels : 2;
        out->total_frames = total;
        uint64_t want = (total <= SFZ_SHORT_LIMIT_FRAMES) ? total : preload_target;
        if (want > total && total > 0) want = total;
        if (want == 0) want = preload_target;
        float *tmp = (float *)calloc((size_t)want * out->channels, sizeof(float));
        float *lr = (float *)calloc((size_t)want * 2, sizeof(float));
        if (tmp && lr) {
            int got = stb_vorbis_get_samples_float_interleaved(vb, (int)out->channels, tmp, (int)(want * out->channels));
            sfz_interleave_to_stereo(tmp, lr, (uint32_t)got, out->channels);
            out->preload_lr = lr;
            out->preload_frames = (uint32_t)got;
            out->fully_resident = ((uint64_t)got < want) || (total > 0 && (uint64_t)got >= total);
            if (out->fully_resident) out->total_frames = (uint64_t)got;
        } else {
            free(lr);
        }
        free(tmp);
        stb_vorbis_close(vb);
    }

    if (!out->preload_lr || out->preload_frames == 0) {
        free(out->preload_lr);
        out->preload_lr = NULL;
        return -1;
    }
    out->path = strdup(path);
    return 0;
}

typedef struct {
    FILE *fp;
    drwav wav;
    drflac *flac;
    stb_vorbis *vorbis;
    int mode;
} SfzSlotHandle;

static void sfz_close_slot_decoder(SfzStreamSlot *sl, SfzSlotHandle *h) {
    if (h->mode == 1) {
        drwav_uninit(&h->wav);
        if (h->fp) fclose(h->fp);
    } else if (h->mode == 2) {
        if (h->flac) drflac_close(h->flac);
        if (h->fp) fclose(h->fp);
    } else if (h->mode == 3) {
        if (h->vorbis) stb_vorbis_close(h->vorbis);
        if (h->fp) fclose(h->fp);
    }
    memset(h, 0, sizeof(*h));
    (void)sl;
}

static int sfz_open_slot_decoder(const char *path, int fmt, uint64_t seek_frame, SfzSlotHandle *h) {
    memset(h, 0, sizeof(*h));
    FILE *fp = sfz_fopen(path, "rb");
    if (!fp) return -1;
    if (fmt == SFZ_FMT_WAV) {
        if (!drwav_init(&h->wav, sfz_dr_read, sfz_wav_seek, sfz_wav_tell, fp, NULL)) {
            fclose(fp);
            return -1;
        }
        if (seek_frame > 0) drwav_seek_to_pcm_frame(&h->wav, seek_frame);
        h->fp = fp;
        h->mode = 1;
        return 0;
    } else if (fmt == SFZ_FMT_FLAC) {
        h->flac = drflac_open(sfz_dr_read, sfz_flac_seek, sfz_flac_tell, fp, NULL);
        if (!h->flac) {
            fclose(fp);
            return -1;
        }
        if (seek_frame > 0) drflac_seek_to_pcm_frame(h->flac, seek_frame);
        h->fp = fp;
        h->mode = 2;
        return 0;
    } else {
        int err = 0;
        h->vorbis = stb_vorbis_open_file(fp, 0, &err, NULL);
        if (!h->vorbis) {
            fclose(fp);
            return -1;
        }
        if (seek_frame > 0) stb_vorbis_seek(h->vorbis, (unsigned int)seek_frame);
        h->fp = fp;
        h->mode = 3;
        return 0;
    }
}

/* Dedicated disk-streaming thread servicing active SPSC ring slots */
static void sfz_worker_step(SfzEngine *eng, SfzSlotHandle *handles, uint32_t *opened_gens, float *scratch) {
    int any_work = 0;
    for (int s = 0; s < SFZ_STREAM_SLOTS; s++) {
        SfzStreamSlot *sl = &eng->streams[s];
        uint32_t cur_gen = __atomic_load_n(&sl->gen, __ATOMIC_ACQUIRE);
        int is_act = __atomic_load_n(&sl->active, __ATOMIC_ACQUIRE);

        if (!is_act || opened_gens[s] != cur_gen) {
            if (handles[s].mode != 0) {
                sfz_close_slot_decoder(sl, &handles[s]);
                opened_gens[s] = 0;
            }
            if (!is_act) continue;
        }

        if (handles[s].mode == 0) {
            sfz_io_lock(eng);
            char path_copy[1024];
            snprintf(path_copy, sizeof(path_copy), "%s", sl->path);
            int fmt = sl->fmt;
            uint64_t start_pos = sl->read_cursor_file;
            sfz_io_unlock(eng);
            if (!path_copy[0] || sfz_open_slot_decoder(path_copy, fmt, start_pos, &handles[s]) != 0) {
                __atomic_store_n(&sl->eof, 1, __ATOMIC_RELEASE);
                continue;
            }
            opened_gens[s] = cur_gen;
        }

        if (__atomic_load_n(&sl->eof, __ATOMIC_ACQUIRE)) continue;

        uint64_t rp = __atomic_load_n(&sl->read_pos, __ATOMIC_ACQUIRE);
        uint64_t wp = sl->write_pos;
        uint64_t buffered = (wp >= rp) ? (wp - rp) : 0;
        if (buffered >= (uint64_t)(SFZ_RING_FRAMES - 4096)) continue;

        any_work = 1;
        uint32_t to_read = 2048;
        uint32_t ch = sl->channels > 0 ? sl->channels : 2;
        if (ch > 8) ch = 8;

        uint64_t got = 0;
        if (handles[s].mode == 1) {
            got = drwav_read_pcm_frames_f32(&handles[s].wav, to_read, scratch);
        } else if (handles[s].mode == 2) {
            got = drflac_read_pcm_frames_f32(handles[s].flac, to_read, scratch);
        } else {
            int n = stb_vorbis_get_samples_float_interleaved(handles[s].vorbis, (int)ch, scratch, (int)(to_read * ch));
            got = (n > 0) ? (uint64_t)n : 0;
        }

        /* Bail cleanly if voice stopped/reassigned while reading */
        if (__atomic_load_n(&sl->gen, __ATOMIC_ACQUIRE) != cur_gen || !__atomic_load_n(&sl->active, __ATOMIC_ACQUIRE)) {
            continue;
        }

        for (uint64_t i = 0; i < got; i++) {
            uint64_t slot_idx = (wp + i) % SFZ_RING_FRAMES;
            if (ch == 1) {
                sl->ring_lr[slot_idx * 2] = scratch[i];
                sl->ring_lr[slot_idx * 2 + 1] = scratch[i];
            } else {
                sl->ring_lr[slot_idx * 2] = scratch[i * ch];
                sl->ring_lr[slot_idx * 2 + 1] = scratch[i * ch + 1];
            }
        }
        wp += got;
        __atomic_store_n(&sl->write_pos, wp, __ATOMIC_RELEASE);

        if (got < to_read) {
            __atomic_store_n(&sl->eof, 1, __ATOMIC_RELEASE);
        }
    }
    (void)any_work;
}

#ifdef _WIN32
static DWORD WINAPI sfz_worker_proc(LPVOID arg)
#else
static void *sfz_worker_proc(void *arg)
#endif
{
    SfzEngine *eng = (SfzEngine *)arg;
    SfzSlotHandle handles[SFZ_STREAM_SLOTS];
    uint32_t opened_gens[SFZ_STREAM_SLOTS];
    memset(handles, 0, sizeof(handles));
    memset(opened_gens, 0, sizeof(opened_gens));
    float *scratch = (float *)calloc(2048 * 8, sizeof(float));

    while (!__atomic_load_n(&eng->thread_stop, __ATOMIC_ACQUIRE)) {
        sfz_worker_step(eng, handles, opened_gens, scratch);
#ifdef _WIN32
        WaitForSingleObject(eng->wake_event, 3);
#else
        usleep(3000);
#endif
    }
    for (int s = 0; s < SFZ_STREAM_SLOTS; s++) {
        if (handles[s].mode != 0) sfz_close_slot_decoder(&eng->streams[s], &handles[s]);
    }
    free(scratch);
    return 0;
}

static void sfz_ensure_worker_started(SfzEngine *eng) {
    if (eng->thread_running) return;
    eng->thread_stop = 0;
#ifdef _WIN32
    eng->wake_event = CreateEventA(NULL, FALSE, FALSE, NULL);
    eng->worker_thread = CreateThread(NULL, 0, sfz_worker_proc, eng, 0, NULL);
#else
    pthread_create(&eng->worker_thread, NULL, sfz_worker_proc, eng);
#endif
    eng->thread_running = 1;
}

/* ----------------- SFZ Text & Note Parser ----------------- */
static int sfz_parse_note_name(const char *val) {
    if (!val || !val[0]) return -1;
    while (*val == ' ' || *val == '\t') val++;
    if (isdigit((unsigned char)val[0]) || val[0] == '-') {
        int v = atoi(val);
        return (v >= 0 && v <= 127) ? v : -1;
    }
    static const int pc_map[7] = {9, 11, 0, 2, 4, 5, 7}; /* A B C D E F G */
    char letter = (char)toupper((unsigned char)val[0]);
    if (letter < 'A' || letter > 'G') return -1;
    int pc = pc_map[letter - 'A'];
    int idx = 1;
    if (val[idx] == '#') {
        pc++;
        idx++;
    } else if (val[idx] == 'b' || val[idx] == 'B') {
        pc--;
        idx++;
    }
    int oct = atoi(val + idx);
    int midi = (oct + 1) * 12 + pc;
    return (midi >= 0 && midi <= 127) ? midi : -1;
}

static int sfz_detect_root_from_filename(const char *path) {
    if (!path) return 60;
    const char *base = strrchr(path, '/');
    const char *bs = strrchr(path, '\\');
    if (bs && (!base || bs > base)) base = bs;
    base = base ? (base + 1) : path;
    char buf[256];
    snprintf(buf, sizeof(buf), "%s", base);
    char *dot = strrchr(buf, '.');
    if (dot) *dot = '\0';
    size_t n = strlen(buf);
    for (int i = (int)n - 1; i >= 0; i--) {
        if (buf[i] == '_' || buf[i] == '-' || buf[i] == ' ' || i == 0) {
            const char *tok = (buf[i] == '_' || buf[i] == '-' || buf[i] == ' ') ? &buf[i + 1] : &buf[i];
            int k = sfz_parse_note_name(tok);
            if (k >= 21 && k <= 108) return k;
        }
    }
    return 60;
}

typedef struct {
    char key[64];
    char val[128];
} SfzMacro;

typedef struct {
    char sample[512];
    char default_path[256];
    int lokey, hikey, lovel, hivel;
    int xfin_lovel, xfin_hivel, xfout_lovel, xfout_hivel;
    int pitch_keycenter, pitch_keytrack, transpose, tune_cents;
    int trigger, sw_lokey, sw_hikey, sw_default, sw_last;
    int seq_length, seq_position, group_id, off_by;
    int loop_mode;
    int64_t loop_start, loop_end;
    uint32_t offset, offset_random;
    float volume_db, pan, amp_veltrack;
    float ampeg_attack, ampeg_hold, ampeg_decay, ampeg_sustain, ampeg_release, ampeg_release_cc64;
    int locc_num[4], locc_val[4], hicc_val[4], locc_count;
} SfzCtxState;

static void sfz_ctx_default(SfzCtxState *st) {
    memset(st, 0, sizeof(*st));
    st->lokey = 0;
    st->hikey = 127;
    st->lovel = 0;
    st->hivel = 127;
    st->xfin_lovel = 0;
    st->xfin_hivel = 0;
    st->xfout_lovel = 127;
    st->xfout_hivel = 127;
    st->pitch_keycenter = 60;
    st->pitch_keytrack = 100;
    st->trigger = SFZ_TRIG_ATTACK;
    st->sw_lokey = -1;
    st->sw_hikey = -1;
    st->sw_default = -1;
    st->sw_last = -1;
    st->seq_length = 1;
    st->seq_position = 1;
    st->loop_mode = -1;
    st->amp_veltrack = 100.0f;
    st->ampeg_attack = 0.002f;
    st->ampeg_sustain = 100.0f;
    st->ampeg_release = 0.30f;
}

typedef struct {
    SfzInstrument *inst;
    char root_dir[768];
    SfzMacro *macros;
    int macro_count;
    int macro_cap;
    SfzCtxState global;
    SfzCtxState master;
    SfzCtxState group;
    SfzCtxState region;
    int section;             /* 0=none/control, 1=global, 2=master, 3=group, 4=region */
    char control_default_path[256];
    int has_region;
} SfzParserEnv;

static void sfz_expand_macros(const SfzParserEnv *env, const char *in, char *out, size_t out_sz) {
    char cur[2048];
    snprintf(cur, sizeof(cur), "%s", in);
    /* Expandlongest macro keys first so $REL021 precedes $REL */
    for (int pass = 0; pass < 3; pass++) {
        int changed = 0;
        for (int i = 0; i < env->macro_count; i++) {
            const char *k = env->macros[i].key;
            const char *v = env->macros[i].val;
            size_t kl = strlen(k), vl = strlen(v);
            if (kl == 0) continue;
            char *search = cur;
            char *hit;
            while ((hit = strstr(search, k)) != NULL) {
                char after = hit[kl];
                if (isalnum((unsigned char)after)) {
                    search = hit + kl;
                    continue;
                }
                size_t cur_len = strlen(cur);
                if (cur_len - kl + vl >= sizeof(cur)) break;
                memmove(hit + vl, hit + kl, strlen(hit + kl) + 1);
                memcpy(hit, v, vl);
                search = hit + vl;
                changed = 1;
            }
        }
        if (!changed) break;
    }
    snprintf(out, out_sz, "%s", cur);
}

static void sfz_add_macro(SfzParserEnv *env, const char *k, const char *v) {
    for (int i = 0; i < env->macro_count; i++) {
        if (strcmp(env->macros[i].key, k) == 0) {
            snprintf(env->macros[i].val, sizeof(env->macros[i].val), "%s", v);
            return;
        }
    }
    if (env->macro_count >= env->macro_cap) {
        int nc = env->macro_cap ? env->macro_cap * 2 : 128;
        SfzMacro *nm = (SfzMacro *)realloc(env->macros, (size_t)nc * sizeof(SfzMacro));
        if (!nm) return;
        env->macros = nm;
        env->macro_cap = nc;
    }
    snprintf(env->macros[env->macro_count].key, 64, "%s", k);
    snprintf(env->macros[env->macro_count].val, 128, "%s", v);
    /* keep sorted longest key first */
    env->macro_count++;
    for (int i = env->macro_count - 1; i > 0; i--) {
        if (strlen(env->macros[i].key) > strlen(env->macros[i - 1].key)) {
            SfzMacro tmp = env->macros[i];
            env->macros[i] = env->macros[i - 1];
            env->macros[i - 1] = tmp;
        } else break;
    }
}

static int sfz_get_or_add_sample(SfzParserEnv *env, const char *sample_rel) {
    SfzInstrument *inst = env->inst;
    char full_rel[768];
    const char *dp = env->region.default_path[0] ? env->region.default_path : env->control_default_path;
    if (dp[0]) {
        snprintf(full_rel, sizeof(full_rel), "%s%s", dp, sample_rel);
    } else {
        snprintf(full_rel, sizeof(full_rel), "%s", sample_rel);
    }
    char full_path[1024];
    sfz_join_path(env->root_dir, full_rel, full_path, sizeof(full_path));

    for (int i = 0; i < inst->sample_count; i++) {
        if (strcmp(inst->samples[i].path, full_path) == 0) return i;
    }
    if (inst->sample_count >= inst->sample_cap) {
        int nc = inst->sample_cap ? inst->sample_cap * 2 : 256;
        SfzSampleAsset *ns = (SfzSampleAsset *)realloc(inst->samples, (size_t)nc * sizeof(SfzSampleAsset));
        if (!ns) return -1;
        inst->samples = ns;
        inst->sample_cap = nc;
    }
    int idx = inst->sample_count++;
    memset(&inst->samples[idx], 0, sizeof(SfzSampleAsset));
    inst->samples[idx].path = strdup(full_path);
    return idx;
}

static void sfz_flush_region(SfzParserEnv *env) {
    if (!env->has_region) return;
    env->has_region = 0;
    if (!env->region.sample[0] || env->region.sample[0] == '*') return;

    int sidx = sfz_get_or_add_sample(env, env->region.sample);
    if (sidx < 0) return;

    SfzInstrument *inst = env->inst;
    if (inst->region_count >= inst->region_cap) {
        int nc = inst->region_cap ? inst->region_cap * 2 : 256;
        SfzRegion *nr = (SfzRegion *)realloc(inst->regions, (size_t)nc * sizeof(SfzRegion));
        if (!nr) return;
        inst->regions = nr;
        inst->region_cap = nc;
    }
    SfzRegion *r = &inst->regions[inst->region_count++];
    memset(r, 0, sizeof(*r));
    r->sample_idx = sidx;
    r->lokey = env->region.lokey;
    r->hikey = env->region.hikey;
    r->lovel = env->region.lovel;
    r->hivel = env->region.hivel;
    r->xfin_lovel = env->region.xfin_lovel;
    r->xfin_hivel = env->region.xfin_hivel;
    r->xfout_lovel = env->region.xfout_lovel;
    r->xfout_hivel = env->region.xfout_hivel;
    r->pitch_keycenter = env->region.pitch_keycenter;
    r->pitch_keytrack = env->region.pitch_keytrack;
    r->transpose = env->region.transpose;
    r->tune_cents = env->region.tune_cents;
    r->trigger = env->region.trigger;
    r->sw_lokey = env->region.sw_lokey;
    r->sw_hikey = env->region.sw_hikey;
    r->sw_last = env->region.sw_last;
    r->seq_length = env->region.seq_length < 1 ? 1 : env->region.seq_length;
    r->seq_position = env->region.seq_position < 1 ? 1 : env->region.seq_position;
    r->group_id = env->region.group_id;
    r->off_by = env->region.off_by;
    r->loop_mode = env->region.loop_mode;
    r->loop_start = env->region.loop_start;
    r->loop_end = env->region.loop_end;
    r->offset = env->region.offset;
    r->offset_random = env->region.offset_random;
    r->volume_db = env->region.volume_db;
    r->pan = env->region.pan;
    r->amp_veltrack = env->region.amp_veltrack;
    r->ampeg_attack = env->region.ampeg_attack;
    r->ampeg_hold = env->region.ampeg_hold;
    r->ampeg_decay = env->region.ampeg_decay;
    r->ampeg_sustain = env->region.ampeg_sustain;
    r->ampeg_release = env->region.ampeg_release;
    r->ampeg_release_cc64 = env->region.ampeg_release_cc64;
    r->locc_count = env->region.locc_count;
    for (int i = 0; i < r->locc_count && i < 4; i++) {
        r->locc_num[i] = env->region.locc_num[i];
        r->locc_val[i] = env->region.locc_val[i];
        r->hicc_val[i] = env->region.hicc_val[i];
    }

    if (inst->sw_lokey < 0 && env->region.sw_lokey >= 0) inst->sw_lokey = env->region.sw_lokey;
    if (inst->sw_hikey < 0 && env->region.sw_hikey >= 0) inst->sw_hikey = env->region.sw_hikey;
    if (inst->sw_default < 0 && env->region.sw_default >= 0) inst->sw_default = env->region.sw_default;
    if (r->loop_mode == SFZ_LOOP_CONT || r->loop_mode == SFZ_LOOP_SUSTAIN) {
        inst->samples[sidx].prefer_loop_resident = 1;
    }
}

static void sfz_set_cc_gate(SfzCtxState *st, int cc, int val, int is_hi) {
    for (int i = 0; i < st->locc_count; i++) {
        if (st->locc_num[i] == cc) {
            if (is_hi) st->hicc_val[i] = val;
            else st->locc_val[i] = val;
            return;
        }
    }
    if (st->locc_count < 4) {
        int i = st->locc_count++;
        st->locc_num[i] = cc;
        st->locc_val[i] = is_hi ? 0 : val;
        st->hicc_val[i] = is_hi ? val : 127;
    }
}

static void sfz_apply_opcode(SfzParserEnv *env, const char *key_in, const char *val) {
    char key[96];
    size_t kl = strlen(key_in);
    if (kl >= sizeof(key)) kl = sizeof(key) - 1;
    for (size_t i = 0; i < kl; i++) key[i] = (char)tolower((unsigned char)key_in[i]);
    key[kl] = '\0';

    if (env->section == 0) {
        if (strcmp(key, "default_path") == 0) {
            snprintf(env->control_default_path, sizeof(env->control_default_path), "%s", val);
            for (char *p = env->control_default_path; *p; p++) if (*p == '\\') *p = '/';
        } else if (strncmp(key, "set_cc", 6) == 0) {
            int cc = atoi(key + 6);
            int cv = atoi(val);
            if (cc >= 0 && cc < SFZ_MAX_CCS) env->inst->cc_init[cc] = (cv < 0 ? 0 : (cv > 127 ? 127 : cv));
        } else if (strncmp(key, "set_hdcc", 8) == 0) {
            int cc = atoi(key + 8);
            double fv = atof(val);
            int cv = (int)llround(fv * 127.0);
            if (cc >= 0 && cc < SFZ_MAX_CCS) env->inst->cc_init[cc] = (cv < 0 ? 0 : (cv > 127 ? 127 : cv));
        }
        return;
    }

    SfzCtxState *st = (env->section == 1) ? &env->global :
                      (env->section == 2) ? &env->master :
                      (env->section == 3) ? &env->group : &env->region;

    if (strcmp(key, "sample") == 0) {
        snprintf(st->sample, sizeof(st->sample), "%s", val);
        for (char *p = st->sample; *p; p++) if (*p == '\\') *p = '/';
    } else if (strcmp(key, "default_path") == 0) {
        snprintf(st->default_path, sizeof(st->default_path), "%s", val);
        for (char *p = st->default_path; *p; p++) if (*p == '\\') *p = '/';
    } else if (strcmp(key, "key") == 0) {
        int n = sfz_parse_note_name(val);
        if (n >= 0) { st->lokey = n; st->hikey = n; st->pitch_keycenter = n; }
    } else if (strcmp(key, "lokey") == 0) {
        int n = sfz_parse_note_name(val);
        if (n >= 0) st->lokey = n;
    } else if (strcmp(key, "hikey") == 0) {
        int n = sfz_parse_note_name(val);
        if (n >= 0) st->hikey = n;
    } else if (strcmp(key, "pitch_keycenter") == 0) {
        int n = sfz_parse_note_name(val);
        if (n >= 0) st->pitch_keycenter = n;
    } else if (strcmp(key, "pitch_keytrack") == 0) {
        st->pitch_keytrack = atoi(val);
    } else if (strcmp(key, "transpose") == 0) {
        st->transpose = atoi(val);
    } else if (strcmp(key, "tune") == 0) {
        st->tune_cents = atoi(val);
    } else if (strcmp(key, "lovel") == 0) {
        st->lovel = atoi(val);
    } else if (strcmp(key, "hivel") == 0) {
        st->hivel = atoi(val);
    } else if (strcmp(key, "xfin_lovel") == 0) {
        st->xfin_lovel = atoi(val);
    } else if (strcmp(key, "xfin_hivel") == 0) {
        st->xfin_hivel = atoi(val);
    } else if (strcmp(key, "xfout_lovel") == 0) {
        st->xfout_lovel = atoi(val);
    } else if (strcmp(key, "xfout_hivel") == 0) {
        st->xfout_hivel = atoi(val);
    } else if (strcmp(key, "trigger") == 0) {
        st->trigger = (strstr(val, "release") != NULL) ? SFZ_TRIG_RELEASE : SFZ_TRIG_ATTACK;
    } else if (strcmp(key, "sw_lokey") == 0) {
        int n = sfz_parse_note_name(val);
        if (n >= 0) st->sw_lokey = n;
    } else if (strcmp(key, "sw_hikey") == 0) {
        int n = sfz_parse_note_name(val);
        if (n >= 0) st->sw_hikey = n;
    } else if (strcmp(key, "sw_default") == 0) {
        int n = sfz_parse_note_name(val);
        if (n >= 0) st->sw_default = n;
    } else if (strcmp(key, "sw_last") == 0) {
        int n = sfz_parse_note_name(val);
        if (n >= 0) st->sw_last = n;
    } else if (strcmp(key, "seq_length") == 0) {
        st->seq_length = atoi(val);
    } else if (strcmp(key, "seq_position") == 0) {
        st->seq_position = atoi(val);
    } else if (strcmp(key, "group") == 0) {
        st->group_id = atoi(val);
    } else if (strcmp(key, "off_by") == 0) {
        st->off_by = atoi(val);
    } else if (strcmp(key, "loop_mode") == 0) {
        if (strcmp(val, "one_shot") == 0) st->loop_mode = SFZ_LOOP_ONESHOT;
        else if (strcmp(val, "loop_continuous") == 0) st->loop_mode = SFZ_LOOP_CONT;
        else if (strcmp(val, "loop_sustain") == 0) st->loop_mode = SFZ_LOOP_SUSTAIN;
        else st->loop_mode = SFZ_LOOP_NONE;
    } else if (strcmp(key, "loop_start") == 0) {
        st->loop_start = strtoll(val, NULL, 10);
    } else if (strcmp(key, "loop_end") == 0) {
        st->loop_end = strtoll(val, NULL, 10);
    } else if (strcmp(key, "offset") == 0) {
        st->offset = (uint32_t)strtoul(val, NULL, 10);
    } else if (strcmp(key, "offset_random") == 0) {
        st->offset_random = (uint32_t)strtoul(val, NULL, 10);
    } else if (strcmp(key, "volume") == 0) {
        st->volume_db = (float)atof(val);
    } else if (strcmp(key, "pan") == 0) {
        st->pan = (float)atof(val);
    } else if (strcmp(key, "amp_veltrack") == 0) {
        st->amp_veltrack = (float)atof(val);
    } else if (strcmp(key, "ampeg_attack") == 0) {
        st->ampeg_attack = (float)atof(val);
    } else if (strcmp(key, "ampeg_hold") == 0) {
        st->ampeg_hold = (float)atof(val);
    } else if (strcmp(key, "ampeg_decay") == 0) {
        st->ampeg_decay = (float)atof(val);
    } else if (strcmp(key, "ampeg_sustain") == 0) {
        st->ampeg_sustain = (float)atof(val);
    } else if (strcmp(key, "ampeg_release") == 0) {
        st->ampeg_release = (float)atof(val);
    } else if (strcmp(key, "ampeg_releasecc64") == 0) {
        st->ampeg_release_cc64 = (float)atof(val);
    } else if (strncmp(key, "locc", 4) == 0 && isdigit((unsigned char)key[4])) {
        sfz_set_cc_gate(st, atoi(key + 4), atoi(val), 0);
    } else if (strncmp(key, "hicc", 4) == 0 && isdigit((unsigned char)key[4])) {
        sfz_set_cc_gate(st, atoi(key + 4), atoi(val), 1);
    }
}

static int sfz_parse_file_rec(SfzParserEnv *env, const char *path, int depth) {
    if (depth > 16) return -1;
    FILE *fp = sfz_fopen(path, "rb");
    if (!fp) return -1;

    char cur_dir[768];
    sfz_path_dirname(path, cur_dir, sizeof(cur_dir));

    char raw_line[2048];
    int in_block_comment = 0;
    while (fgets(raw_line, sizeof(raw_line), fp)) {
        /* Strip block comments and // line comments */
        char cleaned[2048];
        int oi = 0;
        for (int i = 0; raw_line[i] && oi < 2040; i++) {
            if (in_block_comment) {
                if (raw_line[i] == '*' && raw_line[i + 1] == '/') { in_block_comment = 0; i++; }
                continue;
            }
            if (raw_line[i] == '/' && raw_line[i + 1] == '*') { in_block_comment = 1; i++; continue; }
            if (raw_line[i] == '/' && raw_line[i + 1] == '/') break;
            if (raw_line[i] == '\r' || raw_line[i] == '\n') continue;
            cleaned[oi++] = raw_line[i];
        }
        cleaned[oi] = '\0';

        char *p = cleaned;
        while (*p == ' ' || *p == '\t') p++;
        if (!*p) continue;

        /* Tokenize inline #define, inline #include, <header>, and key=val pairs */
        while (*p) {
            while (*p == ' ' || *p == '\t') p++;
            if (!*p) break;

            if (strncmp(p, "#define", 7) == 0 && isspace((unsigned char)p[7])) {
                char *q = p + 7;
                while (*q == ' ' || *q == '\t') q++;
                char kbuf[64];
                int ki = 0;
                while (*q && !isspace((unsigned char)*q) && ki < 63) kbuf[ki++] = *q++;
                kbuf[ki] = '\0';
                while (*q == ' ' || *q == '\t') q++;
                char vbuf[128];
                int vi = 0;
                /* If #define stands at start of line with spaces in value (rare) vs inline before another token */
                char *vscan = q;
                while (*vscan && vi < 127) {
                    if (*vscan == '<' || strncmp(vscan, "#include", 8) == 0 || strncmp(vscan, "#define", 7) == 0) break;
                    if (isspace((unsigned char)*vscan)) {
                        char *peek = vscan;
                        while (*peek && isspace((unsigned char)*peek)) peek++;
                        if (*peek == '\0' || *peek == '<' || *peek == '#') break;
                        char *sc = peek;
                        while (*sc && (isalnum((unsigned char)*sc) || *sc == '_')) sc++;
                        if (sc > peek && *sc == '=') break;
                        /* Single-token macro value when inline syntax follows; stop at space */
                        break;
                    }
                    vbuf[vi++] = *vscan++;
                }
                vbuf[vi] = '\0';
                if (kbuf[0] && vbuf[0]) {
                    char vexp[128];
                    sfz_expand_macros(env, vbuf, vexp, sizeof(vexp));
                    sfz_add_macro(env, kbuf, vexp);
                }
                p = vscan;
                continue;
            }

            if (strncmp(p, "#include", 8) == 0 && isspace((unsigned char)p[8])) {
                char *q1 = strchr(p + 8, '"');
                char *q2 = q1 ? strchr(q1 + 1, '"') : NULL;
                if (q1 && q2 && q2 > q1 + 1) {
                    char inc_raw[512], inc_rel[512];
                    size_t ilen = (size_t)(q2 - q1 - 1);
                    if (ilen >= sizeof(inc_raw)) ilen = sizeof(inc_raw) - 1;
                    memcpy(inc_raw, q1 + 1, ilen);
                    inc_raw[ilen] = '\0';
                    sfz_expand_macros(env, inc_raw, inc_rel, sizeof(inc_rel));
                    char cand1[1024], cand2[1024];
                    sfz_join_path(env->root_dir, inc_rel, cand1, sizeof(cand1));
                    sfz_join_path(cur_dir, inc_rel, cand2, sizeof(cand2));
                    FILE *t1 = sfz_fopen(cand1, "rb");
                    if (t1) {
                        fclose(t1);
                        sfz_parse_file_rec(env, cand1, depth + 1);
                    } else {
                        sfz_parse_file_rec(env, cand2, depth + 1);
                    }
                    p = q2 + 1;
                    continue;
                }
                break;
            }
            if (*p == '<') {
                char *gt = strchr(p + 1, '>');
                if (!gt) break;
                char hdr[32];
                size_t hl = (size_t)(gt - (p + 1));
                if (hl >= sizeof(hdr)) hl = sizeof(hdr) - 1;
                for (size_t i = 0; i < hl; i++) hdr[i] = (char)tolower((unsigned char)p[1 + i]);
                hdr[hl] = '\0';
                p = gt + 1;

                if (strcmp(hdr, "control") == 0) {
                    sfz_flush_region(env);
                    env->section = 0;
                } else if (strcmp(hdr, "global") == 0) {
                    sfz_flush_region(env);
                    sfz_ctx_default(&env->global);
                    env->master = env->global;
                    env->group = env->master;
                    env->section = 1;
                } else if (strcmp(hdr, "master") == 0) {
                    sfz_flush_region(env);
                    env->master = env->global;
                    env->group = env->master;
                    env->section = 2;
                } else if (strcmp(hdr, "group") == 0) {
                    sfz_flush_region(env);
                    env->group = env->master;
                    env->section = 3;
                } else if (strcmp(hdr, "region") == 0) {
                    sfz_flush_region(env);
                    env->region = env->group;
                    env->section = 4;
                    env->has_region = 1;
                } else {
                    sfz_flush_region(env);
                    env->section = 99;
                }
                continue;
            }

            if (env->section == 99) {
                while (*p && *p != '<' && *p != '#') p++;
                continue;
            }

            char *eq = strchr(p, '=');
            if (!eq) break;
            char kraw[96], kbuf[96];
            size_t kl = (size_t)(eq - p);
            if (kl >= sizeof(kraw)) kl = sizeof(kraw) - 1;
            memcpy(kraw, p, kl);
            kraw[kl] = '\0';
            while (kl > 0 && isspace((unsigned char)kraw[kl - 1])) kraw[--kl] = '\0';
            sfz_expand_macros(env, kraw, kbuf, sizeof(kbuf));

            char *vstart = eq + 1;
            char *vend = vstart;
            while (*vend) {
                if (*vend == '<') break;
                if (isspace((unsigned char)*vend)) {
                    char *peek = vend;
                    while (*peek && isspace((unsigned char)*peek)) peek++;
                    if (*peek == '<' || strncmp(peek, "#include", 8) == 0 || strncmp(peek, "#define", 7) == 0) break;
                    char *scan = peek;
                    while (*scan && (isalnum((unsigned char)*scan) || *scan == '_')) scan++;
                    if (scan > peek && *scan == '=') break;
                }
                vend++;
            }
            char vraw[512], vbuf[512];
            size_t vl = (size_t)(vend - vstart);
            if (vl >= sizeof(vraw)) vl = sizeof(vraw) - 1;
            memcpy(vraw, vstart, vl);
            vraw[vl] = '\0';
            while (vl > 0 && isspace((unsigned char)vraw[vl - 1])) vraw[--vl] = '\0';
            sfz_expand_macros(env, vraw, vbuf, sizeof(vbuf));
            sfz_apply_opcode(env, kbuf, vbuf);
            p = vend;
        }
    }
    if (depth == 0) sfz_flush_region(env);
    fclose(fp);
    return 0;
}

/* ----------------- Lifecycle, Load & Unload ----------------- */
static SfzEngine *sfz_engine_create(float sample_rate) {
    SfzEngine *eng = (SfzEngine *)calloc(1, sizeof(SfzEngine));
    if (!eng) return NULL;
    eng->target_sr = sample_rate > 8000.0f ? sample_rate : 44100.0f;
    eng->rng_state = 0x13572468u;
    for (int z = 0; z < SFZ_ZONES; z++) {
        eng->zone_slot_inst[z][0] = -1;
        eng->zone_slot_inst[z][1] = -1;
        eng->zone_sw_key[z] = -1;
        eng->zone_cc[z][7] = 100;
        eng->zone_cc[z][10] = 64;
        eng->zone_cc[z][11] = 127;
    }
    for (int v = 0; v < SFZ_MAX_VOICES; v++) eng->voices[v].stream_slot = -1;
#ifdef _WIN32
    InitializeCriticalSection(&eng->io_lock);
    InitializeCriticalSection(&eng->state_lock);
    InitializeCriticalSection(&eng->rt_lock);
#else
    pthread_mutex_init(&eng->io_lock, NULL);
    pthread_mutex_init(&eng->state_lock, NULL);
    pthread_mutex_init(&eng->rt_lock, NULL);
    pthread_cond_init(&eng->wake_cond, NULL);
#endif
    return eng;
}

static void sfz_free_instrument(SfzInstrument *inst) {
    if (!inst) return;
    for (int i = 0; i < inst->sample_count; i++) {
        free(inst->samples[i].path);
        free(inst->samples[i].preload_lr);
    }
    free(inst->samples);
    free(inst->regions);
    memset(inst, 0, sizeof(*inst));
}

static void sfz_engine_destroy(SfzEngine *eng) {
    if (!eng) return;
    if (eng->thread_running) {
        __atomic_store_n(&eng->thread_stop, 1, __ATOMIC_RELEASE);
        sfz_wake_worker(eng);
#ifdef _WIN32
        WaitForSingleObject(eng->worker_thread, 2000);
        CloseHandle(eng->worker_thread);
        if (eng->wake_event) CloseHandle(eng->wake_event);
#else
        pthread_join(eng->worker_thread, NULL);
        pthread_cond_destroy(&eng->wake_cond);
#endif
    }
    for (int i = 0; i < SFZ_MAX_INSTS; i++) {
        if (eng->insts[i].used) sfz_free_instrument(&eng->insts[i]);
    }
#ifdef _WIN32
    DeleteCriticalSection(&eng->io_lock);
    DeleteCriticalSection(&eng->state_lock);
    DeleteCriticalSection(&eng->rt_lock);
#else
    pthread_mutex_destroy(&eng->io_lock);
    pthread_mutex_destroy(&eng->state_lock);
    pthread_mutex_destroy(&eng->rt_lock);
#endif
    free(eng);
}

static SfzInstrument *sfz_find_inst(SfzEngine *eng, int handle) {
    if (!eng || handle < SFZ_HANDLE_BASE) return NULL;
    int idx = handle - SFZ_HANDLE_BASE;
    if (idx < 0 || idx >= SFZ_MAX_INSTS) return NULL;
    if (!eng->insts[idx].used || eng->insts[idx].handle != handle) return NULL;
    return &eng->insts[idx];
}

static int sfz_load_instrument(SfzEngine *eng, const char *path) {
    if (!eng || !path || !path[0]) return -1;
    sfz_state_lock(eng);

    int free_slot = -1;
    for (int i = 0; i < SFZ_MAX_INSTS; i++) {
        if (eng->insts[i].used && strcmp(eng->insts[i].path, path) == 0) {
            int h = eng->insts[i].handle;
            sfz_state_unlock(eng);
            return h;
        }
        if (free_slot < 0 && !eng->insts[i].used) free_slot = i;
    }
    if (free_slot < 0) {
        sfz_state_unlock(eng);
        return -1;
    }

    SfzInstrument *inst = &eng->insts[free_slot];
    memset(inst, 0, sizeof(*inst));
    inst->cc_init[7] = 100;
    inst->cc_init[10] = 64;
    inst->cc_init[11] = 127;
    inst->sw_lokey = -1;
    inst->sw_hikey = -1;
    inst->sw_default = -1;

    int single_fmt = sfz_detect_fmt(path);
    if (single_fmt != 0) {
        inst->samples = (SfzSampleAsset *)calloc(1, sizeof(SfzSampleAsset));
        inst->regions = (SfzRegion *)calloc(1, sizeof(SfzRegion));
        if (!inst->samples || !inst->regions || sfz_load_sample_metadata(path, &inst->samples[0], SFZ_PRELOAD_FRAMES_HI) != 0) {
            sfz_free_instrument(inst);
            sfz_state_unlock(eng);
            return -1;
        }
        inst->sample_count = 1;
        inst->sample_cap = 1;
        inst->region_count = 1;
        inst->region_cap = 1;
        SfzRegion *r = &inst->regions[0];
        r->lokey = 0;
        r->hikey = 127;
        r->lovel = 0;
        r->hivel = 127;
        r->xfin_hivel = 0;
        r->xfout_lovel = 127;
        r->xfout_hivel = 127;
        r->pitch_keycenter = sfz_detect_root_from_filename(path);
        r->pitch_keytrack = 100;
        r->sw_lokey = -1;
        r->sw_hikey = -1;
        r->sw_last = -1;
        r->seq_length = 1;
        r->seq_position = 1;
        r->loop_mode = inst->samples[0].has_loop ? SFZ_LOOP_CONT : -1;
        r->amp_veltrack = 100.0f;
        r->ampeg_attack = 0.005f;
        r->ampeg_sustain = 100.0f;
        r->ampeg_release = 0.35f;
        inst->preload_bytes = (uint64_t)inst->samples[0].preload_frames * 8ULL;
    } else if (sfz_str_ends_ci(path, ".sfz")) {
        SfzParserEnv env;
        memset(&env, 0, sizeof(env));
        env.inst = inst;
        sfz_path_dirname(path, env.root_dir, sizeof(env.root_dir));
        sfz_ctx_default(&env.global);
        sfz_ctx_default(&env.master);
        sfz_ctx_default(&env.group);
        sfz_ctx_default(&env.region);

        if (sfz_parse_file_rec(&env, path, 0) != 0 || inst->region_count == 0) {
            free(env.macros);
            sfz_free_instrument(inst);
            sfz_state_unlock(eng);
            return -1;
        }
        free(env.macros);

        /* Adaptive preload size so giant sample libraries stay well within memory budget */
        uint32_t preload_target = (inst->sample_count > 700) ? SFZ_PRELOAD_FRAMES_LO : SFZ_PRELOAD_FRAMES_HI;
        int valid_samples = 0;
        uint64_t bytes = 0;
        for (int s = 0; s < inst->sample_count; s++) {
            char *spath = inst->samples[s].path;
            int loop_pref = inst->samples[s].prefer_loop_resident;
            inst->samples[s].path = NULL;
            uint32_t pl = (bytes > SFZ_PRELOAD_BUDGET_BYTES) ? 2048 : preload_target;
            SfzSampleAsset tmp_a;
            memset(&tmp_a, 0, sizeof(tmp_a));
            tmp_a.prefer_loop_resident = (bytes <= SFZ_PRELOAD_BUDGET_BYTES) ? loop_pref : 0;
            inst->samples[s].prefer_loop_resident = tmp_a.prefer_loop_resident;
            if (sfz_load_sample_metadata(spath, &inst->samples[s], pl) == 0) {
                bytes += (uint64_t)inst->samples[s].preload_frames * 8ULL;
                valid_samples++;
            }
            free(spath);
        }
        inst->preload_bytes = bytes;
        if (valid_samples == 0) {
            sfz_free_instrument(inst);
            sfz_state_unlock(eng);
            return -1;
        }
    } else {
        sfz_state_unlock(eng);
        return -1;
    }

    inst->used = 1;
    inst->handle = SFZ_HANDLE_BASE + free_slot;
    snprintf(inst->path, sizeof(inst->path), "%s", path);
    sfz_ensure_worker_started(eng);
    sfz_state_unlock(eng);
    return inst->handle;
}

static int sfz_unload_instrument(SfzEngine *eng, int handle) {
    if (!eng || handle < SFZ_HANDLE_BASE) return -1;
    sfz_state_lock(eng);
    SfzInstrument *inst = sfz_find_inst(eng, handle);
    if (!inst) {
        sfz_state_unlock(eng);
        return -1;
    }
    sfz_rt_lock(eng);
    for (int z = 0; z < SFZ_ZONES; z++) {
        for (int s = 0; s < 2; s++) {
            if (eng->zone_slot_inst[z][s] == handle) eng->zone_slot_inst[z][s] = -1;
        }
    }
    for (int v = 0; v < SFZ_MAX_VOICES; v++) {
        if (eng->voices[v].active && eng->voices[v].inst_handle == handle) {
            int ss = eng->voices[v].stream_slot;
            if (ss >= 0 && ss < SFZ_STREAM_SLOTS) {
                __atomic_store_n(&eng->streams[ss].active, 0, __ATOMIC_RELEASE);
                __atomic_add_fetch(&eng->streams[ss].gen, 1, __ATOMIC_ACQ_REL);
                eng->streams[ss].in_use = 0;
            }
            eng->voices[v].active = 0;
            eng->voices[v].stream_slot = -1;
        }
    }
    sfz_free_instrument(inst);
    sfz_rt_unlock(eng);
    sfz_state_unlock(eng);
    return 0;
}

/* ----------------- RT Audio Event & Voice Handling ----------------- */
static void sfz_release_voice(SfzEngine *eng, SfzVoice *v) {
    if (v->stream_slot >= 0 && v->stream_slot < SFZ_STREAM_SLOTS) {
        SfzStreamSlot *sl = &eng->streams[v->stream_slot];
        __atomic_store_n(&sl->active, 0, __ATOMIC_RELEASE);
        __atomic_add_fetch(&sl->gen, 1, __ATOMIC_ACQ_REL);
        sl->in_use = 0;
        v->stream_slot = -1;
    }
    v->active = 0;
}

static void sfz_bind_zone_slot(SfzEngine *eng, int zone_idx, int slot_idx, int handle) {
    if (!eng || zone_idx < 0 || zone_idx >= SFZ_ZONES || slot_idx < 0 || slot_idx > 1) return;
    eng->zone_slot_inst[zone_idx][slot_idx] = handle;
    SfzInstrument *inst = sfz_find_inst(eng, handle);
    if (inst) {
        for (int c = 0; c < SFZ_MAX_CCS; c++) eng->zone_cc[zone_idx][c] = inst->cc_init[c];
        eng->zone_sw_key[zone_idx] = inst->sw_default;
    }
}

static void sfz_flush_zone_slot(SfzEngine *eng, int zone_idx, int slot_idx) {
    if (!eng) return;
    for (int v = 0; v < SFZ_MAX_VOICES; v++) {
        if (eng->voices[v].active && eng->voices[v].zone_idx == zone_idx && eng->voices[v].slot_idx == slot_idx) {
            sfz_release_voice(eng, &eng->voices[v]);
        }
    }
    if (zone_idx >= 0 && zone_idx < SFZ_ZONES) {
        memset(eng->zone_held_vel[zone_idx], 0, 128);
    }
}

static int sfz_alloc_stream_slot(SfzEngine *eng, const SfzSampleAsset *samp, uint64_t seek_frame) {
    int free_ss = -1;
    for (int s = 0; s < SFZ_STREAM_SLOTS; s++) {
        if (!eng->streams[s].in_use) { free_ss = s; break; }
    }
    if (free_ss < 0) return -1;
    SfzStreamSlot *sl = &eng->streams[free_ss];
    sl->in_use = 1;
    __atomic_store_n(&sl->active, 0, __ATOMIC_RELEASE);
    uint32_t ng = __atomic_add_fetch(&sl->gen, 1, __ATOMIC_ACQ_REL);
    sfz_io_lock(eng);
    snprintf(sl->path, sizeof(sl->path), "%s", samp->path ? samp->path : "");
    sfz_io_unlock(eng);
    sl->fmt = samp->fmt;
    sl->channels = samp->channels;
    sl->total_frames = samp->total_frames;
    sl->read_cursor_file = seek_frame;
    __atomic_store_n(&sl->write_pos, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&sl->read_pos, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&sl->eof, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&sl->active, 1, __ATOMIC_RELEASE);
    sfz_wake_worker(eng);
    (void)ng;
    return free_ss;
}

static int sfz_alloc_voice(SfzEngine *eng) {
    for (int v = 0; v < SFZ_MAX_VOICES; v++) {
        if (!eng->voices[v].active) return v;
    }
    /* Steal oldest releasing voice first, else oldest voice */
    int pick = 0;
    uint64_t best_seq = UINT64_MAX;
    int pick_rel = -1;
    uint64_t best_rel = UINT64_MAX;
    for (int v = 0; v < SFZ_MAX_VOICES; v++) {
        if (eng->voices[v].env_stage == SFZ_ENV_REL && eng->voices[v].started_seq < best_rel) {
            best_rel = eng->voices[v].started_seq;
            pick_rel = v;
        }
        if (eng->voices[v].started_seq < best_seq) {
            best_seq = eng->voices[v].started_seq;
            pick = v;
        }
    }
    int chosen = (pick_rel >= 0) ? pick_rel : pick;
    sfz_release_voice(eng, &eng->voices[chosen]);
    return chosen;
}

static void sfz_spawn_region_voice(SfzEngine *eng, int zone_idx, int slot_idx, int inst_handle,
                                   const SfzInstrument *inst, int ridx, int note, int vel, int trig_type) {
    const SfzRegion *r = &inst->regions[ridx];
    if (r->sample_idx < 0 || r->sample_idx >= inst->sample_count) return;
    const SfzSampleAsset *samp = &inst->samples[r->sample_idx];
    if (!samp->preload_lr || samp->preload_frames == 0) return;

    if (r->group_id > 0) {
        /* off_by voice choke */
        for (int v = 0; v < SFZ_MAX_VOICES; v++) {
            SfzVoice *ov = &eng->voices[v];
            if (ov->active && ov->zone_idx == zone_idx && ov->slot_idx == slot_idx && ov->off_by == r->group_id && ov->env_stage < SFZ_ENV_REL) {
                ov->env_stage = SFZ_ENV_REL;
                ov->env_timer = 0.0;
                ov->rel_start_val = (float)ov->env_val;
                ov->rel_sec = 0.04f;
            }
        }
    }

    int vidx = sfz_alloc_voice(eng);
    SfzVoice *v = &eng->voices[vidx];
    memset(v, 0, sizeof(*v));
    v->active = 1;
    v->zone_idx = zone_idx;
    v->slot_idx = slot_idx;
    v->inst_handle = inst_handle;
    v->region_idx = ridx;
    v->sample_idx = r->sample_idx;
    v->note = note;
    v->off_by = r->off_by;
    v->started_seq = ++eng->voice_seq;
    v->bend_ratio = 1.0;
    v->stream_slot = -1;

    uint32_t start_off = r->offset;
    if (r->offset_random > 0) {
        eng->rng_state = eng->rng_state * 1664525u + 1013904223u;
        start_off += (eng->rng_state % (r->offset_random + 1));
    }
    if (start_off >= samp->preload_frames && !samp->fully_resident) {
        start_off = (samp->preload_frames > 64) ? (samp->preload_frames - 64) : 0;
    }
    if (samp->total_frames > 0 && start_off >= samp->total_frames) start_off = 0;
    v->pos_src = (double)start_off;

    double semitones = ((double)(note - r->pitch_keycenter) * ((double)r->pitch_keytrack / 100.0))
                     + (double)r->transpose + ((double)r->tune_cents / 100.0);
    double sr_ratio = (double)samp->sample_rate / (double)eng->target_sr;
    v->phase_inc_base = sr_ratio * pow(2.0, semitones / 12.0);

    float vel_norm = (float)vel / 127.0f;
    float veltrack = r->amp_veltrack / 100.0f;
    float vel_gain = (1.0f - veltrack) + veltrack * (vel_norm * vel_norm);
    /* Velocity crossfade in/out */
    if (r->xfin_hivel > r->xfin_lovel && vel <= r->xfin_hivel) {
        float t = (float)(vel - r->xfin_lovel) / (float)(r->xfin_hivel - r->xfin_lovel);
        vel_gain *= sqrtf(t < 0.0f ? 0.0f : (t > 1.0f ? 1.0f : t));
    }
    if (r->xfout_hivel > r->xfout_lovel && vel >= r->xfout_lovel) {
        float t = 1.0f - (float)(vel - r->xfout_lovel) / (float)(r->xfout_hivel - r->xfout_lovel);
        vel_gain *= sqrtf(t < 0.0f ? 0.0f : (t > 1.0f ? 1.0f : t));
    }

    float reg_db_gain = powf(10.0f, r->volume_db / 20.0f);
    if (trig_type == SFZ_TRIG_RELEASE) vel_gain *= 0.55f;
    float pan_norm = (r->pan + 100.0f) * 0.005f;
    if (pan_norm < 0.0f) pan_norm = 0.0f;
    if (pan_norm > 1.0f) pan_norm = 1.0f;
    float total_g = vel_gain * reg_db_gain * 0.72f;
    v->gain_l = total_g * cosf(pan_norm * (float)(M_PI * 0.5)) * 1.41421356f;
    v->gain_r = total_g * sinf(pan_norm * (float)(M_PI * 0.5)) * 1.41421356f;

    v->atk_sec = r->ampeg_attack > 0.001f ? r->ampeg_attack : 0.001f;
    v->hold_sec = r->ampeg_hold > 0.0f ? r->ampeg_hold : 0.0f;
    v->dec_sec = r->ampeg_decay > 0.001f ? r->ampeg_decay : 0.001f;
    v->sus_level = (r->ampeg_sustain < 0.0f ? 0.0f : (r->ampeg_sustain > 100.0f ? 100.0f : r->ampeg_sustain)) * 0.01f;
    v->rel_sec = r->ampeg_release > 0.01f ? r->ampeg_release : 0.25f;
    v->env_stage = SFZ_ENV_ATK;
    v->env_val = 0.0;
    v->env_timer = 0.0;

    int lm = r->loop_mode;
    if (lm < 0) lm = samp->has_loop ? SFZ_LOOP_CONT : SFZ_LOOP_NONE;
    v->loop_mode = lm;
    v->loop_start = (r->loop_start > 0) ? (uint64_t)r->loop_start : samp->loop_start;
    v->loop_end = (r->loop_end > 0) ? (uint64_t)r->loop_end : samp->loop_end;
    if (v->loop_end <= v->loop_start || (samp->total_frames > 0 && v->loop_end >= samp->total_frames)) {
        if (samp->has_loop && samp->loop_end > samp->loop_start) {
            v->loop_start = samp->loop_start;
            v->loop_end = samp->loop_end;
        } else {
            v->loop_mode = SFZ_LOOP_NONE;
        }
    }

    /* Open background streaming ring only when file exceeds preload */
    if (!samp->fully_resident && samp->preload_frames > 0) {
        int ss = sfz_alloc_stream_slot(eng, samp, samp->preload_frames);
        if (ss >= 0) {
            v->stream_slot = ss;
            v->stream_gen = __atomic_load_n(&eng->streams[ss].gen, __ATOMIC_ACQUIRE);
        }
    }
}

static int sfz_region_matches(const SfzEngine *eng, int zone_idx, const SfzInstrument *inst, int ridx, int note, int vel, int trig) {
    const SfzRegion *r = &inst->regions[ridx];
    if (r->trigger != trig) return 0;
    if (note < r->lokey || note > r->hikey) return 0;
    if (vel < r->lovel || vel > r->hivel) return 0;
    if (r->sw_last >= 0 && eng->zone_sw_key[zone_idx] >= 0 && r->sw_last != eng->zone_sw_key[zone_idx]) return 0;
    if (r->seq_length > 1) {
        uint32_t rr = (eng->zone_rr_ctr[zone_idx] % (uint32_t)r->seq_length) + 1;
        if (rr != (uint32_t)r->seq_position) return 0;
    }
    for (int i = 0; i < r->locc_count; i++) {
        int cc = r->locc_num[i];
        int cv = (cc >= 0 && cc < SFZ_MAX_CCS) ? eng->zone_cc[zone_idx][cc] : 0;
        if (cv < r->locc_val[i] || cv > r->hicc_val[i]) return 0;
    }
    return 1;
}

static void sfz_note_on(SfzEngine *eng, int zone_idx, int slot_idx, int note, int vel) {
    if (!eng || zone_idx < 0 || zone_idx >= SFZ_ZONES || note < 0 || note > 127 || vel <= 0) return;
    int handle = eng->zone_slot_inst[zone_idx][slot_idx];
    SfzInstrument *inst = sfz_find_inst(eng, handle);
    if (!inst) return;

    if (inst->sw_lokey >= 0 && note >= inst->sw_lokey && note <= inst->sw_hikey) {
        eng->zone_sw_key[zone_idx] = note;
        return;
    }

    eng->zone_rr_ctr[zone_idx]++;
    eng->zone_held_vel[zone_idx][note] = (uint8_t)vel;

    for (int i = 0; i < inst->region_count; i++) {
        if (sfz_region_matches(eng, zone_idx, inst, i, note, vel, SFZ_TRIG_ATTACK)) {
            sfz_spawn_region_voice(eng, zone_idx, slot_idx, handle, inst, i, note, vel, SFZ_TRIG_ATTACK);
        }
    }
}

static void sfz_note_off(SfzEngine *eng, int zone_idx, int slot_idx, int note) {
    if (!eng || zone_idx < 0 || zone_idx >= SFZ_ZONES || note < 0 || note > 127) return;
    int pedal_down = eng->zone_cc[zone_idx][64] >= 64;
    for (int v = 0; v < SFZ_MAX_VOICES; v++) {
        SfzVoice *vo = &eng->voices[v];
        if (!vo->active || vo->zone_idx != zone_idx || vo->slot_idx != slot_idx || vo->note != note) continue;
        if (vo->loop_mode == SFZ_LOOP_ONESHOT) continue;
        if (pedal_down) {
            vo->sustained = 1;
        } else if (vo->env_stage < SFZ_ENV_REL) {
            vo->env_stage = SFZ_ENV_REL;
            vo->env_timer = 0.0;
            vo->rel_start_val = (float)vo->env_val;
        }
    }
    if (!pedal_down) {
        int vel = eng->zone_held_vel[zone_idx][note];
        eng->zone_held_vel[zone_idx][note] = 0;
        if (vel > 0) {
            int handle = eng->zone_slot_inst[zone_idx][slot_idx];
            SfzInstrument *inst = sfz_find_inst(eng, handle);
            if (inst) {
                for (int i = 0; i < inst->region_count; i++) {
                    if (sfz_region_matches(eng, zone_idx, inst, i, note, vel, SFZ_TRIG_RELEASE)) {
                        sfz_spawn_region_voice(eng, zone_idx, slot_idx, handle, inst, i, note, vel, SFZ_TRIG_RELEASE);
                    }
                }
            }
        }
    }
}

static void sfz_cc(SfzEngine *eng, int zone_idx, int slot_idx, int cc_num, int val) {
    if (!eng || zone_idx < 0 || zone_idx >= SFZ_ZONES || cc_num < 0 || cc_num >= SFZ_MAX_CCS) return;
    int prev = eng->zone_cc[zone_idx][cc_num];
    eng->zone_cc[zone_idx][cc_num] = val;
    if (cc_num == 64 && prev >= 64 && val < 64) {
        for (int v = 0; v < SFZ_MAX_VOICES; v++) {
            SfzVoice *vo = &eng->voices[v];
            if (vo->active && vo->zone_idx == zone_idx && vo->sustained && vo->env_stage < SFZ_ENV_REL) {
                vo->sustained = 0;
                vo->env_stage = SFZ_ENV_REL;
                vo->env_timer = 0.0;
                vo->rel_start_val = (float)vo->env_val;
            }
        }
    }
    (void)slot_idx;
}

static void sfz_pitch_bend(SfzEngine *eng, int zone_idx, int slot_idx, int bend_14) {
    if (!eng) return;
    double semi = ((double)(bend_14 - 8192) / 8192.0) * 2.0;
    double ratio = pow(2.0, semi / 12.0);
    for (int v = 0; v < SFZ_MAX_VOICES; v++) {
        if (eng->voices[v].active && eng->voices[v].zone_idx == zone_idx && eng->voices[v].slot_idx == slot_idx) {
            eng->voices[v].bend_ratio = ratio;
        }
    }
}

static int sfz_has_active_for_inst(SfzEngine *eng, int handle) {
    if (!eng) return 0;
    for (int v = 0; v < SFZ_MAX_VOICES; v++) {
        if (eng->voices[v].active && eng->voices[v].inst_handle == handle) return 1;
    }
    return 0;
}

static int sfz_active_voice_count(SfzEngine *eng) {
    if (!eng) return 0;
    int c = 0;
    for (int v = 0; v < SFZ_MAX_VOICES; v++) if (eng->voices[v].active) c++;
    return c;
}

static void sfz_sample_fetch(SfzEngine *eng, SfzVoice *v, const SfzSampleAsset *samp, uint64_t idx, float *ol, float *or_) {
    if (idx < samp->preload_frames) {
        *ol = samp->preload_lr[idx * 2];
        *or_ = samp->preload_lr[idx * 2 + 1];
        return;
    }
    if (v->stream_slot >= 0 && v->stream_slot < SFZ_STREAM_SLOTS) {
        SfzStreamSlot *sl = &eng->streams[v->stream_slot];
        uint64_t rel_idx = idx - samp->preload_frames;
        uint64_t wp = __atomic_load_n(&sl->write_pos, __ATOMIC_ACQUIRE);
        if (rel_idx < wp) {
            uint64_t dist = wp - rel_idx;
            if (dist <= SFZ_RING_FRAMES) {
                uint64_t rmod = rel_idx % SFZ_RING_FRAMES;
                *ol = sl->ring_lr[rmod * 2];
                *or_ = sl->ring_lr[rmod * 2 + 1];
                if (rel_idx > __atomic_load_n(&sl->read_pos, __ATOMIC_RELAXED)) {
                    __atomic_store_n(&sl->read_pos, rel_idx, __ATOMIC_RELEASE);
                }
                return;
            }
        } else if (!__atomic_load_n(&sl->eof, __ATOMIC_ACQUIRE)) {
            eng->underruns++;
            sfz_wake_worker(eng);
        }
    }
    *ol = 0.0f;
    *or_ = 0.0f;
}

static void sfz_render_zones(SfzEngine *eng, float zone_bufs[][4096], int frames) {
    if (!eng || frames <= 0) return;
    if (sfz_rt_trylock(eng) != 0) return;
    double dt = 1.0 / (double)eng->target_sr;

    for (int v = 0; v < SFZ_MAX_VOICES; v++) {
        SfzVoice *vo = &eng->voices[v];
        if (!vo->active) continue;
        SfzInstrument *inst = sfz_find_inst(eng, vo->inst_handle);
        if (!inst || vo->sample_idx < 0 || vo->sample_idx >= inst->sample_count) {
            sfz_release_voice(eng, vo);
            continue;
        }
        const SfzSampleAsset *samp = &inst->samples[vo->sample_idx];
        int bus = vo->zone_idx * 2 + (vo->slot_idx & 1);
        float *out_l = zone_bufs[bus * 2];
        float *out_r = zone_bufs[bus * 2 + 1];
        double step = vo->phase_inc_base * vo->bend_ratio;

        for (int i = 0; i < frames; i++) {
            uint64_t i0 = (uint64_t)vo->pos_src;
            if (samp->total_frames > 0 && i0 >= samp->total_frames) {
                if ((vo->loop_mode == SFZ_LOOP_CONT || (vo->loop_mode == SFZ_LOOP_SUSTAIN && vo->env_stage < SFZ_ENV_REL)) && vo->loop_end > vo->loop_start) {
                    vo->pos_src = (double)vo->loop_start;
                    i0 = vo->loop_start;
                } else {
                    sfz_release_voice(eng, vo);
                    break;
                }
            } else if ((vo->loop_mode == SFZ_LOOP_CONT || (vo->loop_mode == SFZ_LOOP_SUSTAIN && vo->env_stage < SFZ_ENV_REL))
                       && vo->loop_end > vo->loop_start && i0 >= vo->loop_end) {
                vo->pos_src -= (double)(vo->loop_end - vo->loop_start);
                i0 = (uint64_t)vo->pos_src;
            }

            float f0l, f0r, f1l, f1r;
            uint64_t i1 = i0 + 1;
            if (samp->total_frames > 0 && i1 >= samp->total_frames) i1 = samp->total_frames - 1;
            sfz_sample_fetch(eng, vo, samp, i0, &f0l, &f0r);
            sfz_sample_fetch(eng, vo, samp, i1, &f1l, &f1r);
            float frac = (float)(vo->pos_src - (double)i0);
            float sl = f0l + frac * (f1l - f0l);
            float sr_s = f0r + frac * (f1r - f0r);
            vo->pos_src += step;

            /* ADSR Envelope step */
            vo->env_timer += dt;
            if (vo->env_stage == SFZ_ENV_ATK) {
                double t = vo->env_timer / (double)vo->atk_sec;
                if (t >= 1.0) {
                    vo->env_val = 1.0;
                    vo->env_stage = (vo->hold_sec > 0.0f) ? SFZ_ENV_HOLD : (vo->sus_level < 0.999f ? SFZ_ENV_DEC : SFZ_ENV_SUS);
                    vo->env_timer = 0.0;
                } else {
                    vo->env_val = t;
                }
            } else if (vo->env_stage == SFZ_ENV_HOLD) {
                vo->env_val = 1.0;
                if (vo->env_timer >= (double)vo->hold_sec) {
                    vo->env_stage = (vo->sus_level < 0.999f) ? SFZ_ENV_DEC : SFZ_ENV_SUS;
                    vo->env_timer = 0.0;
                }
            } else if (vo->env_stage == SFZ_ENV_DEC) {
                double t = vo->env_timer / (double)vo->dec_sec;
                if (t >= 1.0) {
                    vo->env_val = (double)vo->sus_level;
                    vo->env_stage = SFZ_ENV_SUS;
                } else {
                    vo->env_val = 1.0 - t * (1.0 - (double)vo->sus_level);
                }
            } else if (vo->env_stage == SFZ_ENV_SUS) {
                vo->env_val = (double)vo->sus_level;
            } else if (vo->env_stage == SFZ_ENV_REL) {
                double t = vo->env_timer / (double)vo->rel_sec;
                if (t >= 1.0) {
                    sfz_release_voice(eng, vo);
                    break;
                }
                vo->env_val = (double)vo->rel_start_val * (1.0 - t) * (1.0 - t);
            }

            float eg = (float)vo->env_val;
            out_l[i] += sl * vo->gain_l * eg;
            out_r[i] += sr_s * vo->gain_r * eg;
        }
    }
    sfz_rt_unlock(eng);
}

static void sfz_set_sample_rate(SfzEngine *eng, float sr) {
    if (!eng || sr < 8000.0f) return;
    eng->target_sr = sr;
}

static void sfz_panic_all(SfzEngine *eng) {
    if (!eng) return;
    for (int z = 0; z < SFZ_ZONES; z++) {
        sfz_flush_zone_slot(eng, z, 0);
        sfz_flush_zone_slot(eng, z, 1);
    }
}

static void sfz_get_stats(SfzEngine *eng, int *out_insts, int *out_voices, long long *out_preload_kb, uint64_t *out_underruns) {
    int ic = 0, vc = 0;
    uint64_t kb = 0;
    if (eng) {
        for (int i = 0; i < SFZ_MAX_INSTS; i++) {
            if (eng->insts[i].used) {
                ic++;
                kb += eng->insts[i].preload_bytes / 1024ULL;
            }
        }
        for (int v = 0; v < SFZ_MAX_VOICES; v++) {
            if (eng->voices[v].active) vc++;
        }
        if (out_underruns) *out_underruns = eng->underruns;
    } else if (out_underruns) {
        *out_underruns = 0;
    }
    if (out_insts) *out_insts = ic;
    if (out_voices) *out_voices = vc;
    if (out_preload_kb) *out_preload_kb = (long long)kb;
}

#endif /* STAGERIG_SFZ_C */
