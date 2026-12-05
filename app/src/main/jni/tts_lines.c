/*
 * tts_lines.c —— 听书文件「行数 / 行号 ↔ 字节偏移」的高性能实现。
 *
 * 只吃 ParcelFileDescriptor 的 raw fd（SAF / FileProvider / 普通文件都适用）：
 * 内部用 pread 按显式偏移读，大 buffer + memchr 线性扫描，绝不建任何索引、
 * 不把正文读进 JVM。**关键是 pread 不改动 fd 的读写位置**：TtsBookReader 用
 * 同一个 fd 包 FileInputStream 读行，UI（空闲显示）与 producer（朗读）会并发
 * 调用本模块。旧实现 dup(fd)+lseek+read 虽然拿到独立 fd，但 dup 出来的 fd
 * 与原 fd 共享文件偏移——一次行号扫描会把 reader 的读取位置顶走，跳行后
 * 第一条常被从半个 UTF-8 字符处读出来（界面出现 U+FFFD 菱形问号，朗读也错），
 * 播过一条后 UI 不再并行扫描就恢复正常，正好对应「每次跳转只有第一句坏」。
 *
 * 行定义与 Kotlin 侧一致：以 '\n' (0x0A) 分隔；末尾无换行的非空内容也算一行；
 * 空文件 0 行。UTF-8 的续字节都 >= 0x80，不会与 0x0A 混淆，直接按字节数即可。
 */
#include <jni.h>
#include <errno.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define TTS_SCAN_BUF (256 * 1024)

/*
 * 按绝对偏移读满 count 字节。pread 不改 fd 位置；短读继续补，中断重试。
 * 返回实际读到的字节数，失败返回 -1。
 */
static ssize_t pread_all(int fd, void* buf, size_t count, off_t offset) {
    char* p = (char*)buf;
    size_t got = 0;
    while (got < count) {
        ssize_t n = pread(fd, p + got, count - got, offset + (off_t)got);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) break; /* EOF */
        got += (size_t)n;
    }
    return (ssize_t)got;
}

/* 统计 '\n' 数量；文件非空且末字节不是 '\n' 时补一行。失败返回 -1。 */
static jint tts_count_lines(int fd) {
    char* buf = (char*)malloc(TTS_SCAN_BUF);
    if (!buf) return -1;

    jint lines = 0;
    int saw_data = 0;
    int last_nl = 0;
    off_t pos = 0;
    ssize_t n = 0;
    while ((n = pread_all(fd, buf, TTS_SCAN_BUF, pos)) > 0) {
        saw_data = 1;
        const char* p = buf;
        const char* end = buf + n;
        while ((p = (const char*)memchr(p, '\n', (size_t)(end - p))) != NULL) {
            lines++;
            p++;
        }
        last_nl = (buf[n - 1] == '\n');
        pos += n;
    }
    free(buf);
    if (n < 0) return -1;
    if (saw_data && !last_nl) lines++;
    return lines;
}

/* 第 line 行（0 基）的行首字节偏移；越界 / 失败返回 -1。line<=0 恒为 0。 */
static jlong tts_line_offset(int fd, jint line) {
    if (line <= 0) return 0;
    char* buf = (char*)malloc(TTS_SCAN_BUF);
    if (!buf) return -1;

    jint cur = 0;
    jlong result = -1;
    off_t pos = 0;
    ssize_t n = 0;
    while ((n = pread_all(fd, buf, TTS_SCAN_BUF, pos)) > 0) {
        const char* p = buf;
        const char* end = buf + n;
        while (p < end) {
            const char* nl = (const char*)memchr(p, '\n', (size_t)(end - p));
            if (!nl) { p = end; break; }
            pos += (nl - p) + 1;
            cur++;
            /* 第 line 行的行首就是第 line 个 '\n' 之后。末行即使没有 '\n'，
               它的行首同样在倒数第二个 '\n' 之后被这里命中，无需额外分支。 */
            if (cur == line) { result = (jlong)pos; goto done; }
            p = nl + 1;
        }
    }
    if (n < 0) result = -1;
done:
    free(buf);
    return result;
}

/* 字节偏移所在行的 0 基行号 = [0, offset) 内的换行数。失败返回 -1。 */
static jint tts_offset_line(int fd, jlong offset) {
    if (offset <= 0) return 0;
    char* buf = (char*)malloc(TTS_SCAN_BUF);
    if (!buf) return -1;

    jint lines = 0;
    jlong left = offset;
    off_t pos = 0;
    ssize_t n = 0;
    while (left > 0) {
        size_t want = (left < (jlong)TTS_SCAN_BUF) ? (size_t)left : TTS_SCAN_BUF;
        n = pread_all(fd, buf, want, pos);
        if (n <= 0) break;
        const char* p = buf;
        const char* end = buf + n;
        while ((p = (const char*)memchr(p, '\n', (size_t)(end - p))) != NULL) {
            lines++;
            p++;
        }
        left -= n;
        pos += n;
    }
    free(buf);
    if (n < 0) return -1;
    return lines;
}

JNIEXPORT jint JNICALL
Java_com_bd_tts_audiobook_TtsNative_countLines(JNIEnv* env, jclass cls, jint fd) {
    (void)env; (void)cls;
    return tts_count_lines(fd);
}

JNIEXPORT jlong JNICALL
Java_com_bd_tts_audiobook_TtsNative_lineToOffset(JNIEnv* env, jclass cls, jint fd, jint line) {
    (void)env; (void)cls;
    return tts_line_offset(fd, line);
}

JNIEXPORT jint JNICALL
Java_com_bd_tts_audiobook_TtsNative_offsetToLine(JNIEnv* env, jclass cls, jint fd, jlong offset) {
    (void)env; (void)cls;
    return tts_offset_line(fd, offset);
}
