#define GHOSTTY_STATIC
#include <ghostty/vt.h>
#include <jni.h>
#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define JNI_CLASS_PREFIX Java_com_appevol_agentsterm_terminal_GhosttyVtNative_
#define JNI_SEL_CLASS_PREFIX Java_com_appevol_agentsterm_terminal_GhosttyVtSelectionNative_
#define JNI_CONCAT_INNER(a, b) a##b
#define JNI_CONCAT(a, b) JNI_CONCAT_INNER(a, b)
#define JNI_FN(name) JNI_CONCAT(JNI_CLASS_PREFIX, name)
#define JNI_SEL_FN(name) JNI_CONCAT(JNI_SEL_CLASS_PREFIX, name)

#define MAX_TERMINAL_COLS 1024
#define MAX_TERMINAL_ROWS 512

#define DEFAULT_SCROLLBACK_BYTES (4u * 1024u * 1024u)
#define MIN_SCROLLBACK_BYTES (64u * 1024u)
#define MAX_SCROLLBACK_BYTES (64u * 1024u * 1024u)

#define MAX_PTY_QUERY_REPLY_BYTES (256u * 1024u)
#define MAX_PTY_PASTE_BYTES (16u * 1024u * 1024u)
#define PTY_OUT_RETAIN_MAX_BYTES (16u * 1024u)

typedef struct {
  uint8_t* data;
  size_t len;
  size_t cap;
} ByteBuf;

static bool bytebuf_reserve_capped(ByteBuf* buf, size_t extra, size_t max_cap) {
  if (extra > max_cap || buf->len > max_cap - extra) return false;
  size_t needed = buf->len + extra;
  if (needed <= buf->cap) return true;
  size_t new_cap = buf->cap == 0 ? 4096u : buf->cap;
  while (new_cap < needed) {
    if (new_cap >= max_cap || new_cap > (max_cap / 2u)) {
      new_cap = max_cap;
      break;
    }
    new_cap *= 2u;
  }
  if (new_cap > max_cap) new_cap = max_cap;
  uint8_t* next = (uint8_t*)realloc(buf->data, new_cap);
  if (next == NULL) return false;
  buf->data = next;
  buf->cap = new_cap;
  return true;
}

static bool bytebuf_append_capped(ByteBuf* buf,
                                  const uint8_t* src,
                                  size_t len,
                                  size_t max_cap) {
  if (len == 0) return true;
  if (!bytebuf_reserve_capped(buf, len, max_cap)) return false;
  memcpy(buf->data + buf->len, src, len);
  buf->len += len;
  return true;
}

static bool bytebuf_append(ByteBuf* buf, const uint8_t* src, size_t len) {
  return bytebuf_append_capped(buf, src, len, SIZE_MAX);
}

static void bytebuf_reset_and_shrink(ByteBuf* buf, size_t max_retained_cap) {
  buf->len = 0;
  if (buf->cap > max_retained_cap) {
    free(buf->data);
    buf->data = NULL;
    buf->cap = 0;
  }
}

static bool terminal_dims_valid(jint cols, jint rows) {
  return cols >= 1 && rows >= 1 && cols <= MAX_TERMINAL_COLS && rows <= MAX_TERMINAL_ROWS;
}

static size_t clamp_scrollback_bytes(jlong max_scrollback_bytes) {
  if (max_scrollback_bytes <= 0) {
    return DEFAULT_SCROLLBACK_BYTES;
  }
  if (max_scrollback_bytes < (jlong)MIN_SCROLLBACK_BYTES) {
    return MIN_SCROLLBACK_BYTES;
  }
  if (max_scrollback_bytes > (jlong)MAX_SCROLLBACK_BYTES) {
    return MAX_SCROLLBACK_BYTES;
  }
  return (size_t)max_scrollback_bytes;
}

static uint16_t read_u16_le(const uint8_t* p) {
  return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static uint32_t read_u32_le(const uint8_t* p) {
  return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) |
         ((uint32_t)p[3] << 24);
}

/* Fast-fail oversized v1 snapshot headers before libghostty-vt allocates a grid. */
static bool snapshot_v1_header_dims_allowed(const uint8_t* data, size_t len) {
  if (len < 10u || memcmp(data, "GHOSTSNP", 8u) != 0) return true;
  if (read_u16_le(data + 8u) != 1u) return true;

  size_t pos = 10u;
  while (len - pos >= 10u) {
    uint16_t tag = read_u16_le(data + pos);
    uint32_t payload_len = read_u32_le(data + pos + 2u);
    pos += 10u;
    if ((size_t)payload_len > len - pos) return true;
    if (tag == 1u) { /* TERMINAL record */
      if (payload_len < 4u) return false;
      uint16_t cols = read_u16_le(data + pos);
      uint16_t rows = read_u16_le(data + pos + 2u);
      return terminal_dims_valid((jint)cols, (jint)rows);
    }
    pos += (size_t)payload_len;
  }
  return true;
}

static bool bytebuf_u8(ByteBuf* buf, uint8_t v) {
  return bytebuf_append(buf, &v, 1);
}

static bool bytebuf_u16_be(ByteBuf* buf, uint16_t v) {
  uint8_t tmp[2] = {(uint8_t)(v >> 8), (uint8_t)(v & 0xFFu)};
  return bytebuf_append(buf, tmp, 2);
}

static bool bytebuf_u32_be(ByteBuf* buf, uint32_t v) {
  uint8_t tmp[4] = {
      (uint8_t)((v >> 24) & 0xFFu),
      (uint8_t)((v >> 16) & 0xFFu),
      (uint8_t)((v >> 8) & 0xFFu),
      (uint8_t)(v & 0xFFu),
  };
  return bytebuf_append(buf, tmp, 4);
}

static uint32_t rgb_to_argb(GhosttyColorRgb c) {
  return 0xFF000000u | ((uint32_t)c.r << 16) | ((uint32_t)c.g << 8) | (uint32_t)c.b;
}

static GhosttyColorRgb rgb_from_int(jint rgb) {
  GhosttyColorRgb c;
  c.r = (uint8_t)((rgb >> 16) & 0xFF);
  c.g = (uint8_t)((rgb >> 8) & 0xFF);
  c.b = (uint8_t)(rgb & 0xFF);
  return c;
}

typedef struct {
  GhosttyTerminal terminal;
  GhosttyRenderState render_state;
  GhosttyRenderStateRowIterator row_iter;
  GhosttyRenderStateRowCells row_cells;
  GhosttyKeyEncoder key_encoder;
  GhosttyKeyEvent key_event;
  ByteBuf pty_out;
  ByteBuf frame_buf;
  size_t max_scrollback_bytes;
  size_t pty_out_limit;
  bool suppress_pty_writes;
  bool pty_out_overflow;
  bool bell_rung;
  bool title_changed;
  bool selection_dirty;
} GhosttyHandle;

static void on_write_pty(GhosttyTerminal terminal,
                         void* userdata,
                         const uint8_t* data,
                         size_t len) {
  (void)terminal;
  GhosttyHandle* h = (GhosttyHandle*)userdata;
  if (h == NULL || h->suppress_pty_writes || h->pty_out_overflow || data == NULL || len == 0) {
    return;
  }
  size_t limit = h->pty_out_limit > 0 ? h->pty_out_limit : MAX_PTY_QUERY_REPLY_BYTES;
  if (!bytebuf_append_capped(&h->pty_out, data, len, limit)) {
    h->pty_out_overflow = true;
    h->pty_out.len = 0;
  }
}

static void on_bell(GhosttyTerminal terminal, void* userdata) {
  (void)terminal;
  GhosttyHandle* h = (GhosttyHandle*)userdata;
  if (h != NULL) h->bell_rung = true;
}

static void on_title_changed(GhosttyTerminal terminal, void* userdata) {
  (void)terminal;
  GhosttyHandle* h = (GhosttyHandle*)userdata;
  if (h != NULL) h->title_changed = true;
}

static void configure_terminal_callbacks(GhosttyHandle* h, size_t max_scrollback_bytes) {
  if (max_scrollback_bytes > 0) {
    (void)ghostty_terminal_set(
        h->terminal, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_BYTES, &max_scrollback_bytes);
  }
  const size_t cont_max = 4096;
  (void)ghostty_terminal_set(
      h->terminal, GHOSTTY_TERMINAL_OPT_CONTINUATION_MAX_BYTES, &cont_max);
  (void)ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_USERDATA, h);
  (void)ghostty_terminal_set(
      h->terminal, GHOSTTY_TERMINAL_OPT_WRITE_PTY, (const void*)on_write_pty);
  (void)ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_BELL, (const void*)on_bell);
  (void)ghostty_terminal_set(
      h->terminal, GHOSTTY_TERMINAL_OPT_TITLE_CHANGED, (const void*)on_title_changed);
}

static GhosttyHandle* from_jlong(jlong ptr) {
  if (ptr == 0) return NULL;
  return (GhosttyHandle*)(uintptr_t)ptr;
}

static jbyteArray bytes_to_jbytearray(JNIEnv* env, const uint8_t* data, size_t len) {
  if (data == NULL || len == 0 || len > (size_t)INT32_MAX) return NULL;
  jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
  if (arr == NULL) return NULL;
  (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte*)data);
  return arr;
}

JNIEXPORT jlong JNICALL JNI_FN(nativeCreate)(JNIEnv* env,
                                             jclass clazz,
                                             jint cols,
                                             jint rows,
                                             jlong max_scrollback_bytes) {
  (void)env;
  (void)clazz;
  if (!terminal_dims_valid(cols, rows)) return 0;

  GhosttyHandle* h = (GhosttyHandle*)calloc(1, sizeof(GhosttyHandle));
  if (h == NULL) return 0;

  if (ghostty_terminal_new(NULL, &h->terminal, (uint16_t)cols, (uint16_t)rows) != GHOSTTY_SUCCESS ||
      ghostty_render_state_new(NULL, &h->render_state) != GHOSTTY_SUCCESS ||
      ghostty_render_state_row_iterator_new(NULL, &h->row_iter) != GHOSTTY_SUCCESS ||
      ghostty_render_state_row_cells_new(NULL, &h->row_cells) != GHOSTTY_SUCCESS ||
      ghostty_key_encoder_new(NULL, &h->key_encoder) != GHOSTTY_SUCCESS ||
      ghostty_key_event_new(NULL, &h->key_event) != GHOSTTY_SUCCESS) {
    if (h->key_event) ghostty_key_event_free(h->key_event);
    if (h->key_encoder) ghostty_key_encoder_free(h->key_encoder);
    if (h->row_cells) ghostty_render_state_row_cells_free(h->row_cells);
    if (h->row_iter) ghostty_render_state_row_iterator_free(h->row_iter);
    if (h->render_state) ghostty_render_state_free(h->render_state);
    if (h->terminal) ghostty_terminal_free(h->terminal);
    free(h);
    return 0;
  }

  size_t sb = clamp_scrollback_bytes(max_scrollback_bytes);
  h->max_scrollback_bytes = sb;
  h->pty_out_limit = MAX_PTY_QUERY_REPLY_BYTES;
  h->suppress_pty_writes = true;
  configure_terminal_callbacks(h, sb);
  return (jlong)(uintptr_t)h;
}

JNIEXPORT void JNICALL JNI_FN(nativeDestroy)(JNIEnv* env, jclass clazz, jlong handle_ptr) {
  (void)env;
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL) return;
  if (h->key_event) ghostty_key_event_free(h->key_event);
  if (h->key_encoder) ghostty_key_encoder_free(h->key_encoder);
  if (h->row_cells) ghostty_render_state_row_cells_free(h->row_cells);
  if (h->row_iter) ghostty_render_state_row_iterator_free(h->row_iter);
  if (h->render_state) ghostty_render_state_free(h->render_state);
  if (h->terminal) ghostty_terminal_free(h->terminal);
  free(h->pty_out.data);
  free(h->frame_buf.data);
  free(h);
}

JNIEXPORT void JNICALL JNI_FN(nativeReset)(JNIEnv* env, jclass clazz, jlong handle_ptr) {
  (void)env;
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return;
  ghostty_terminal_reset(h->terminal);
  h->selection_dirty = true;
}

JNIEXPORT jboolean JNICALL JNI_FN(nativeResize)(JNIEnv* env,
                                                jclass clazz,
                                                jlong handle_ptr,
                                                jint cols,
                                                jint rows,
                                                jint cell_width_px,
                                                jint cell_height_px) {
  (void)env;
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL || !terminal_dims_valid(cols, rows)) {
    return JNI_FALSE;
  }
  uint32_t cw = cell_width_px > 0 ? (uint32_t)cell_width_px : 10u;
  uint32_t ch = cell_height_px > 0 ? (uint32_t)cell_height_px : 20u;
  GhosttyResult res =
      ghostty_terminal_resize(h->terminal, (uint16_t)cols, (uint16_t)rows, cw, ch);
  return res == GHOSTTY_SUCCESS ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL JNI_FN(nativeSetColors)(JNIEnv* env,
                                               jclass clazz,
                                               jlong handle_ptr,
                                               jint fg_rgb,
                                               jint bg_rgb,
                                               jint cursor_rgb,
                                               jintArray palette_rgb) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return;

  GhosttyColorRgb fg = rgb_from_int(fg_rgb);
  GhosttyColorRgb bg = rgb_from_int(bg_rgb);
  GhosttyColorRgb cur = rgb_from_int(cursor_rgb);
  (void)ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND, &fg);
  (void)ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND, &bg);
  (void)ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_COLOR_CURSOR, &cur);

  if (palette_rgb != NULL) {
    jsize n = (*env)->GetArrayLength(env, palette_rgb);
    if (n > 0) {
      GhosttyColorRgb palette[256];
      ghostty_color_palette_default(palette);
      jsize copy_n = n < 256 ? n : 256;
      jint* elems = (*env)->GetIntArrayElements(env, palette_rgb, NULL);
      if (elems != NULL) {
        for (jsize i = 0; i < copy_n; i++) {
          palette[i] = rgb_from_int(elems[i]);
        }
        (*env)->ReleaseIntArrayElements(env, palette_rgb, elems, JNI_ABORT);
        if (copy_n <= 16) {
          ghostty_color_palette_generate(palette, NULL, &bg, &fg, false, palette);
        }
        (void)ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_COLOR_PALETTE, palette);
      }
    }
  }
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeWriteVt)(JNIEnv* env,
                                                   jclass clazz,
                                                   jlong handle_ptr,
                                                   jbyteArray data,
                                                   jint offset,
                                                   jint length,
                                                   jboolean suppress_replies) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL || data == NULL || length <= 0 || offset < 0) {
    return NULL;
  }
  jsize total = (*env)->GetArrayLength(env, data);
  if (offset > total || length > total - offset) return NULL;

  jbyte* ptr = (*env)->GetByteArrayElements(env, data, NULL);
  if (ptr == NULL) return NULL;

  h->pty_out.len = 0;
  h->pty_out_overflow = false;
  h->pty_out_limit = MAX_PTY_QUERY_REPLY_BYTES;
  h->suppress_pty_writes = (suppress_replies == JNI_TRUE);
  ghostty_terminal_vt_write(h->terminal, (const uint8_t*)(ptr + offset), (size_t)length);
  h->suppress_pty_writes = true;

  (*env)->ReleaseByteArrayElements(env, data, ptr, JNI_ABORT);

  if (h->pty_out_overflow || h->pty_out.len == 0) {
    h->pty_out_overflow = false;
    bytebuf_reset_and_shrink(&h->pty_out, PTY_OUT_RETAIN_MAX_BYTES);
    return NULL;
  }
  jbyteArray out = bytes_to_jbytearray(env, h->pty_out.data, h->pty_out.len);
  bytebuf_reset_and_shrink(&h->pty_out, PTY_OUT_RETAIN_MAX_BYTES);
  return out;
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeEncodeKey)(JNIEnv* env,
                                                     jclass clazz,
                                                     jlong handle_ptr,
                                                     jint key,
                                                     jint mods,
                                                     jint action,
                                                     jbyteArray utf8_bytes,
                                                     jint unshifted_codepoint) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL || h->key_encoder == NULL || h->key_event == NULL) {
    return NULL;
  }

  (void)ghostty_key_encoder_set_from_terminal(h->key_encoder, h->terminal);
  (void)ghostty_key_event_set_action(h->key_event, (GhosttyKeyAction)action);
  (void)ghostty_key_event_set_key(h->key_event, (GhosttyKey)key);
  (void)ghostty_key_event_set_mods(h->key_event, (GhosttyMods)mods);
  (void)ghostty_key_event_set_consumed_mods(h->key_event, 0);
  (void)ghostty_key_event_set_composing(h->key_event, false);
  (void)ghostty_key_event_set_unshifted_codepoint(
      h->key_event, unshifted_codepoint >= 0 ? (uint32_t)unshifted_codepoint : 0u);

  jbyte* utf8_ptr = NULL;
  jsize utf8_len = 0;
  if (utf8_bytes != NULL) {
    utf8_len = (*env)->GetArrayLength(env, utf8_bytes);
    if (utf8_len > 0) {
      utf8_ptr = (*env)->GetByteArrayElements(env, utf8_bytes, NULL);
    }
  }
  GhosttyString gs = {
      .ptr = (const uint8_t*)utf8_ptr,
      .len = utf8_ptr != NULL ? (size_t)utf8_len : 0u,
  };
  (void)ghostty_key_event_set_utf8(h->key_event, gs);

  uint8_t out_buf[256];
  size_t written = 0;
  GhosttyResult res =
      ghostty_key_encoder_encode(h->key_encoder, h->key_event, out_buf, sizeof(out_buf), &written);

  if (utf8_ptr != NULL) {
    GhosttyString empty = {0};
    (void)ghostty_key_event_set_utf8(h->key_event, empty);
    (*env)->ReleaseByteArrayElements(env, utf8_bytes, utf8_ptr, JNI_ABORT);
  }
  if (res != GHOSTTY_SUCCESS || written == 0) return NULL;
  return bytes_to_jbytearray(env, out_buf, written);
}

typedef struct {
  const uint8_t* ptr;
  size_t len;
} PasteReaderCtx;

static bool paste_mime_read(void* userdata, GhosttyString mime, GhosttyWriter writer) {
  (void)mime;
  PasteReaderCtx* ctx = (PasteReaderCtx*)userdata;
  if (ctx == NULL || ctx->ptr == NULL || ctx->len == 0) return true;
  return writer.write(writer.userdata, ctx->ptr, ctx->len);
}

JNIEXPORT jboolean JNICALL JNI_FN(nativeIsPasteSafe)(JNIEnv* env, jclass clazz, jbyteArray data) {
  (void)clazz;
  if (data == NULL) return JNI_TRUE;
  jsize len = (*env)->GetArrayLength(env, data);
  if (len <= 0) return JNI_TRUE;
  jbyte* ptr = (*env)->GetByteArrayElements(env, data, NULL);
  if (ptr == NULL) return JNI_FALSE;
  bool safe = ghostty_paste_is_safe((const char*)ptr, (size_t)len);
  (*env)->ReleaseByteArrayElements(env, data, ptr, JNI_ABORT);
  return safe ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeEncodePaste)(JNIEnv* env,
                                                       jclass clazz,
                                                       jlong handle_ptr,
                                                       jbyteArray data,
                                                       jboolean allow_unsafe) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL || data == NULL) return NULL;
  jsize len = (*env)->GetArrayLength(env, data);
  if (len <= 0) return NULL;

  jbyte* ptr = (*env)->GetByteArrayElements(env, data, NULL);
  if (ptr == NULL) return NULL;

  PasteReaderCtx ctx = {.ptr = (const uint8_t*)ptr, .len = (size_t)len};
  GhosttyString mime = {.ptr = (const uint8_t*)"text/plain", .len = 10};
  GhosttyPaste paste = {
      .size = sizeof(paste),
      .location = GHOSTTY_CLIPBOARD_LOCATION_STANDARD,
      .source = GHOSTTY_PASTE_SOURCE_CLIPBOARD,
      .mimes = &mime,
      .mimes_len = 1,
      .reader = {.read = paste_mime_read, .userdata = &ctx},
      .allow_unsafe = (allow_unsafe == JNI_TRUE),
  };

  h->pty_out.len = 0;
  h->pty_out_overflow = false;
  h->pty_out_limit = MAX_PTY_PASTE_BYTES;
  h->suppress_pty_writes = false;
  bool pasted = false;
  GhosttyResult res = ghostty_terminal_paste(h->terminal, &paste, &pasted);
  h->suppress_pty_writes = true;
  (*env)->ReleaseByteArrayElements(env, data, ptr, JNI_ABORT);

  if (res != GHOSTTY_SUCCESS || !pasted || h->pty_out_overflow || h->pty_out.len == 0) {
    h->pty_out_overflow = false;
    bytebuf_reset_and_shrink(&h->pty_out, PTY_OUT_RETAIN_MAX_BYTES);
    return NULL;
  }
  jbyteArray out = bytes_to_jbytearray(env, h->pty_out.data, h->pty_out.len);
  bytebuf_reset_and_shrink(&h->pty_out, PTY_OUT_RETAIN_MAX_BYTES);
  return out;
}

JNIEXPORT void JNICALL JNI_FN(nativeScrollViewport)(JNIEnv* env,
                                                    jclass clazz,
                                                    jlong handle_ptr,
                                                    jint tag,
                                                    jint delta) {
  (void)env;
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return;
  GhosttyTerminalScrollViewport sv;
  memset(&sv, 0, sizeof(sv));
  if (tag == 0) {
    sv.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_TOP;
  } else if (tag == 1) {
    sv.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_BOTTOM;
  } else {
    sv.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA;
    sv.value.delta = (intptr_t)delta;
  }
  (void)ghostty_terminal_scroll_viewport(h->terminal, sv);
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeGetTitleUtf8)(JNIEnv* env,
                                                        jclass clazz,
                                                        jlong handle_ptr) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return NULL;
  GhosttyString title = {0};
  if (ghostty_terminal_get(h->terminal, GHOSTTY_TERMINAL_DATA_TITLE, &title) != GHOSTTY_SUCCESS) {
    return NULL;
  }
  h->title_changed = false;
  if (title.ptr == NULL || title.len == 0) return NULL;
  return bytes_to_jbytearray(env, title.ptr, title.len);
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeSnapshotEncode)(JNIEnv* env,
                                                          jclass clazz,
                                                          jlong handle_ptr) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return NULL;
  uint8_t* snap = NULL;
  size_t snap_len = 0;
  if (ghostty_snapshot_encode_alloc(h->terminal, NULL, &snap, &snap_len) != GHOSTTY_SUCCESS ||
      snap == NULL || snap_len == 0) {
    return NULL;
  }
  jbyteArray arr = bytes_to_jbytearray(env, snap, snap_len);
  ghostty_free(NULL, snap, snap_len);
  return arr;
}

JNIEXPORT jboolean JNICALL JNI_FN(nativeSnapshotDecode)(JNIEnv* env,
                                                        jclass clazz,
                                                        jlong handle_ptr,
                                                        jbyteArray data) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || data == NULL) return JNI_FALSE;
  jsize len = (*env)->GetArrayLength(env, data);
  if (len <= 0) return JNI_FALSE;
  jbyte* ptr = (*env)->GetByteArrayElements(env, data, NULL);
  if (ptr == NULL) return JNI_FALSE;

  if (!snapshot_v1_header_dims_allowed((const uint8_t*)ptr, (size_t)len)) {
    (*env)->ReleaseByteArrayElements(env, data, ptr, JNI_ABORT);
    return JNI_FALSE;
  }

  GhosttySnapshotDecoder decoder = NULL;
  GhosttyResult res =
      ghostty_snapshot_decoder_new_buf(NULL, &decoder, (const uint8_t*)ptr, (size_t)len);
  GhosttyTerminal decoded = NULL;
  if (res == GHOSTTY_SUCCESS) {
    res = ghostty_snapshot_decoder_decode(decoder, &decoded);
  }
  if (decoder != NULL) ghostty_snapshot_decoder_free(decoder);
  (*env)->ReleaseByteArrayElements(env, data, ptr, JNI_ABORT);

  if (res != GHOSTTY_SUCCESS || decoded == NULL) return JNI_FALSE;

  uint16_t decoded_cols = 0;
  uint16_t decoded_rows = 0;
  if (ghostty_terminal_get(decoded, GHOSTTY_TERMINAL_DATA_COLS, &decoded_cols) != GHOSTTY_SUCCESS ||
      ghostty_terminal_get(decoded, GHOSTTY_TERMINAL_DATA_ROWS, &decoded_rows) != GHOSTTY_SUCCESS ||
      !terminal_dims_valid((jint)decoded_cols, (jint)decoded_rows)) {
    ghostty_terminal_free(decoded);
    return JNI_FALSE;
  }

  if (h->terminal != NULL) {
    ghostty_terminal_free(h->terminal);
  }
  h->terminal = decoded;
  h->selection_dirty = true;
  configure_terminal_callbacks(h, h->max_scrollback_bytes);
  return JNI_TRUE;
}

static bool viewport_grid_ref(GhosttyTerminal terminal,
                              jint col,
                              jint row,
                              bool clamp,
                              GhosttyGridRef* out_ref,
                              GhosttyPoint* out_point) {
  if (terminal == NULL || out_ref == NULL) return false;
  uint16_t cols = 0;
  uint16_t rows = 0;
  if (ghostty_terminal_get(terminal, GHOSTTY_TERMINAL_DATA_COLS, &cols) != GHOSTTY_SUCCESS ||
      ghostty_terminal_get(terminal, GHOSTTY_TERMINAL_DATA_ROWS, &rows) != GHOSTTY_SUCCESS ||
      cols == 0 || rows == 0) {
    return false;
  }
  if (!clamp && (col < 0 || row < 0 || col >= (jint)cols || row >= (jint)rows)) {
    return false;
  }
  uint16_t clamped_col =
      col < 0 ? 0u : (col >= (jint)cols ? (uint16_t)(cols - 1u) : (uint16_t)col);
  uint32_t clamped_row =
      row < 0 ? 0u : (row >= (jint)rows ? (uint32_t)(rows - 1u) : (uint32_t)row);
  GhosttyPoint pt;
  memset(&pt, 0, sizeof(pt));
  pt.tag = GHOSTTY_POINT_TAG_VIEWPORT;
  pt.value.coordinate.x = clamped_col;
  pt.value.coordinate.y = clamped_row;
  if (out_point != NULL) *out_point = pt;
  memset(out_ref, 0, sizeof(*out_ref));
  return ghostty_terminal_grid_ref(terminal, pt, out_ref) == GHOSTTY_SUCCESS;
}

static jbyteArray format_selection_utf8(JNIEnv* env,
                                        GhosttyTerminal terminal,
                                        const GhosttySelection* sel,
                                        bool unwrap,
                                        bool trim) {
  if (terminal == NULL) return NULL;
  GhosttyFormatter fmt = NULL;
  if (ghostty_formatter_terminal_new(NULL, &fmt, terminal) != GHOSTTY_SUCCESS || fmt == NULL) {
    return NULL;
  }
  GhosttyFormatterFormat emit = GHOSTTY_FORMATTER_FORMAT_PLAIN;
  (void)ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_EMIT, &emit);
  (void)ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_UNWRAP, &unwrap);
  (void)ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_TRIM, &trim);
  if (sel != NULL) {
    if (ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_SELECTION, sel) != GHOSTTY_SUCCESS) {
      ghostty_formatter_free(fmt);
      return NULL;
    }
  }
  uint8_t* ptr = NULL;
  size_t len = 0;
  GhosttyResult res = ghostty_formatter_format_alloc(fmt, NULL, &ptr, &len);
  ghostty_formatter_free(fmt);
  if (res != GHOSTTY_SUCCESS || ptr == NULL || len == 0) {
    if (ptr != NULL) ghostty_free(NULL, ptr, len);
    return NULL;
  }
  jbyteArray arr = bytes_to_jbytearray(env, ptr, len);
  ghostty_free(NULL, ptr, len);
  return arr;
}

JNIEXPORT jboolean JNICALL JNI_SEL_FN(nativeSelectWord)(JNIEnv* env,
                                                        jclass clazz,
                                                        jlong handle_ptr,
                                                        jint col,
                                                        jint row) {
  (void)env;
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return JNI_FALSE;

  GhosttyGridRef ref;
  if (!viewport_grid_ref(h->terminal, col, row, true, &ref, NULL)) return JNI_FALSE;

  GhosttyTerminalSelectWordOptions opts = GHOSTTY_INIT_SIZED(GhosttyTerminalSelectWordOptions);
  opts.ref = ref;

  GhosttySelection sel;
  memset(&sel, 0, sizeof(sel));
  if (ghostty_terminal_select_word(h->terminal, &opts, &sel) != GHOSTTY_SUCCESS) {
    sel.start = ref;
    sel.end = ref;
    sel.rectangle = false;
  }
  if (ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &sel) != GHOSTTY_SUCCESS) {
    return JNI_FALSE;
  }
  h->selection_dirty = true;
  return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL JNI_SEL_FN(nativeSelectLine)(JNIEnv* env,
                                                        jclass clazz,
                                                        jlong handle_ptr,
                                                        jint col,
                                                        jint row) {
  (void)env;
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return JNI_FALSE;

  GhosttyGridRef ref;
  if (!viewport_grid_ref(h->terminal, col, row, true, &ref, NULL)) return JNI_FALSE;

  GhosttyTerminalSelectLineOptions opts = GHOSTTY_INIT_SIZED(GhosttyTerminalSelectLineOptions);
  opts.ref = ref;
  opts.semantic_prompt_boundary = false;

  GhosttySelection sel;
  memset(&sel, 0, sizeof(sel));
  if (ghostty_terminal_select_line(h->terminal, &opts, &sel) != GHOSTTY_SUCCESS) {
    return JNI_FALSE;
  }
  if (ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &sel) != GHOSTTY_SUCCESS) {
    return JNI_FALSE;
  }
  h->selection_dirty = true;
  return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL JNI_SEL_FN(nativeSelectAll)(JNIEnv* env, jclass clazz, jlong handle_ptr) {
  (void)env;
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return JNI_FALSE;

  GhosttySelection sel;
  memset(&sel, 0, sizeof(sel));
  if (ghostty_terminal_select_all(h->terminal, &sel) != GHOSTTY_SUCCESS) {
    return JNI_FALSE;
  }
  if (ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &sel) != GHOSTTY_SUCCESS) {
    return JNI_FALSE;
  }
  h->selection_dirty = true;
  return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL JNI_SEL_FN(nativeSetSelectionRange)(JNIEnv* env,
                                                               jclass clazz,
                                                               jlong handle_ptr,
                                                               jint start_col,
                                                               jint start_row,
                                                               jint end_col,
                                                               jint end_row) {
  (void)env;
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return JNI_FALSE;

  GhosttySelection sel;
  memset(&sel, 0, sizeof(sel));
  if (!viewport_grid_ref(h->terminal, start_col, start_row, true, &sel.start, NULL) ||
      !viewport_grid_ref(h->terminal, end_col, end_row, true, &sel.end, NULL)) {
    return JNI_FALSE;
  }
  sel.rectangle = false;
  if (ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &sel) != GHOSTTY_SUCCESS) {
    return JNI_FALSE;
  }
  h->selection_dirty = true;
  return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL JNI_SEL_FN(nativeBeginSelectionHandleDrag)(JNIEnv* env,
                                                                      jclass clazz,
                                                                      jlong handle_ptr,
                                                                      jboolean is_start_handle) {
  (void)env;
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return JNI_FALSE;

  GhosttySelection sel;
  memset(&sel, 0, sizeof(sel));
  if (ghostty_terminal_get(h->terminal, GHOSTTY_TERMINAL_DATA_SELECTION, &sel) != GHOSTTY_SUCCESS) {
    return JNI_FALSE;
  }
  GhosttySelection ordered;
  memset(&ordered, 0, sizeof(ordered));
  GhosttySelectionOrder desired = is_start_handle == JNI_TRUE ? GHOSTTY_SELECTION_ORDER_REVERSE
                                                              : GHOSTTY_SELECTION_ORDER_FORWARD;
  if (ghostty_terminal_selection_ordered(h->terminal, &sel, desired, &ordered) != GHOSTTY_SUCCESS) {
    return JNI_FALSE;
  }
  if (ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &ordered) !=
      GHOSTTY_SUCCESS) {
    return JNI_FALSE;
  }
  return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL JNI_SEL_FN(nativeExtendSelection)(JNIEnv* env,
                                                             jclass clazz,
                                                             jlong handle_ptr,
                                                             jint col,
                                                             jint row) {
  (void)env;
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return JNI_FALSE;

  GhosttySelection sel;
  memset(&sel, 0, sizeof(sel));
  if (ghostty_terminal_get(h->terminal, GHOSTTY_TERMINAL_DATA_SELECTION, &sel) != GHOSTTY_SUCCESS) {
    return JNI_FALSE;
  }
  GhosttyGridRef next_end;
  if (!viewport_grid_ref(h->terminal, col, row, true, &next_end, NULL)) return JNI_FALSE;
  sel.end = next_end;
  if (ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &sel) != GHOSTTY_SUCCESS) {
    return JNI_FALSE;
  }
  h->selection_dirty = true;
  return JNI_TRUE;
}

JNIEXPORT void JNICALL JNI_SEL_FN(nativeClearSelection)(JNIEnv* env,
                                                        jclass clazz,
                                                        jlong handle_ptr) {
  (void)env;
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return;
  (void)ghostty_terminal_set(h->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, NULL);
  h->selection_dirty = true;
}

JNIEXPORT jbyteArray JNICALL JNI_SEL_FN(nativeGetSelectionTextUtf8)(JNIEnv* env,
                                                                    jclass clazz,
                                                                    jlong handle_ptr) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return NULL;
  GhosttySelection sel;
  memset(&sel, 0, sizeof(sel));
  if (ghostty_terminal_get(h->terminal, GHOSTTY_TERMINAL_DATA_SELECTION, &sel) != GHOSTTY_SUCCESS) {
    return NULL;
  }
  return format_selection_utf8(env, h->terminal, &sel, true, true);
}

JNIEXPORT jbyteArray JNICALL JNI_SEL_FN(nativeGetViewportTextUtf8)(JNIEnv* env,
                                                                   jclass clazz,
                                                                   jlong handle_ptr) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return NULL;
  uint16_t cols = 0;
  uint16_t rows = 0;
  if (ghostty_terminal_get(h->terminal, GHOSTTY_TERMINAL_DATA_COLS, &cols) != GHOSTTY_SUCCESS ||
      ghostty_terminal_get(h->terminal, GHOSTTY_TERMINAL_DATA_ROWS, &rows) != GHOSTTY_SUCCESS ||
      cols == 0 || rows == 0) {
    return NULL;
  }
  GhosttySelection sel;
  memset(&sel, 0, sizeof(sel));
  if (!viewport_grid_ref(h->terminal, 0, 0, false, &sel.start, NULL) ||
      !viewport_grid_ref(h->terminal, (jint)(cols - 1u), (jint)(rows - 1u), false, &sel.end,
                         NULL)) {
    return NULL;
  }
  sel.rectangle = false;
  return format_selection_utf8(env, h->terminal, &sel, true, true);
}

JNIEXPORT jbyteArray JNICALL JNI_SEL_FN(nativeGetHyperlinkUriUtf8)(JNIEnv* env,
                                                                   jclass clazz,
                                                                   jlong handle_ptr,
                                                                   jint col,
                                                                   jint row) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return NULL;
  GhosttyGridRef ref;
  if (!viewport_grid_ref(h->terminal, col, row, false, &ref, NULL)) return NULL;

  size_t needed = 0;
  GhosttyResult res = ghostty_grid_ref_hyperlink_uri(&ref, NULL, 0, &needed);
  if (res != GHOSTTY_OUT_OF_SPACE || needed == 0 || needed > 8192u) {
    return NULL;
  }
  uint8_t* buf = (uint8_t*)malloc(needed);
  if (buf == NULL) return NULL;
  size_t written = 0;
  res = ghostty_grid_ref_hyperlink_uri(&ref, buf, needed, &written);
  if (res != GHOSTTY_SUCCESS || written == 0) {
    free(buf);
    return NULL;
  }
  jbyteArray out = bytes_to_jbytearray(env, buf, written);
  free(buf);
  return out;
}

JNIEXPORT jbyteArray JNICALL JNI_SEL_FN(nativeGetLogicalLineAtViewport)(JNIEnv* env,
                                                                        jclass clazz,
                                                                        jlong handle_ptr,
                                                                        jint col,
                                                                        jint row) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL) return NULL;

  GhosttyGridRef ref;
  GhosttyPoint pt;
  if (!viewport_grid_ref(h->terminal, col, row, false, &ref, &pt)) return NULL;

  GhosttyTerminalSelectLineOptions opts = GHOSTTY_INIT_SIZED(GhosttyTerminalSelectLineOptions);
  opts.ref = ref;
  opts.semantic_prompt_boundary = false;

  GhosttySelection line_sel;
  memset(&line_sel, 0, sizeof(line_sel));
  if (ghostty_terminal_select_line(h->terminal, &opts, &line_sel) != GHOSTTY_SUCCESS) {
    return NULL;
  }
  bool contains = false;
  if (ghostty_terminal_selection_contains(h->terminal, &line_sel, pt, &contains) !=
          GHOSTTY_SUCCESS ||
      !contains) {
    return NULL;
  }

  GhosttySelection ordered;
  memset(&ordered, 0, sizeof(ordered));
  if (ghostty_terminal_selection_ordered(h->terminal, &line_sel, GHOSTTY_SELECTION_ORDER_FORWARD,
                                         &ordered) != GHOSTTY_SUCCESS) {
    return NULL;
  }

  GhosttyFormatter fmt = NULL;
  if (ghostty_formatter_terminal_new(NULL, &fmt, h->terminal) != GHOSTTY_SUCCESS || fmt == NULL) {
    return NULL;
  }
  GhosttyFormatterFormat emit = GHOSTTY_FORMATTER_FORMAT_PLAIN;
  bool unwrap = true;
  bool trim_true = true;
  bool trim_false = false;
  (void)ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_EMIT, &emit);
  (void)ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_UNWRAP, &unwrap);
  (void)ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_TRIM, &trim_true);
  (void)ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_SELECTION, &ordered);

  uint8_t* full_ptr = NULL;
  size_t full_len = 0;
  GhosttyResult full_res = ghostty_formatter_format_alloc(fmt, NULL, &full_ptr, &full_len);
  if (full_res != GHOSTTY_SUCCESS || full_ptr == NULL || full_len == 0) {
    if (full_ptr != NULL) ghostty_free(NULL, full_ptr, full_len);
    ghostty_formatter_free(fmt);
    return NULL;
  }

  GhosttySelection prefix_sel = {.start = ordered.start, .end = ref, .rectangle = false};
  (void)ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_TRIM, &trim_false);
  (void)ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_SELECTION, &prefix_sel);
  uint8_t* prefix_ptr = NULL;
  size_t prefix_len = 0;
  if (ghostty_formatter_format_alloc(fmt, NULL, &prefix_ptr, &prefix_len) != GHOSTTY_SUCCESS) {
    prefix_len = 0;
  }
  if (prefix_ptr != NULL) ghostty_free(NULL, prefix_ptr, prefix_len);
  ghostty_formatter_free(fmt);

  if (prefix_len > full_len) prefix_len = full_len;

  ByteBuf packed = {0};
  jbyteArray arr = NULL;
  if (bytebuf_u32_be(&packed, (uint32_t)prefix_len) &&
      bytebuf_append(&packed, full_ptr, full_len)) {
    arr = bytes_to_jbytearray(env, packed.data, packed.len);
  }
  free(packed.data);
  ghostty_free(NULL, full_ptr, full_len);
  return arr;
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeCaptureFrame)(JNIEnv* env,
                                                        jclass clazz,
                                                        jlong handle_ptr,
                                                        jboolean force_full) {
  (void)clazz;
  GhosttyHandle* h = from_jlong(handle_ptr);
  if (h == NULL || h->terminal == NULL || h->render_state == NULL) return NULL;

  if (ghostty_render_state_update(h->render_state, h->terminal) != GHOSTTY_SUCCESS) {
    return NULL;
  }

  GhosttyRenderStateDirty dirty = GHOSTTY_RENDER_STATE_DIRTY_FALSE;
  (void)ghostty_render_state_get(h->render_state, GHOSTTY_RENDER_STATE_DATA_DIRTY, &dirty);
  bool selection_dirty = h->selection_dirty;
  if (force_full == JNI_TRUE) {
    dirty = GHOSTTY_RENDER_STATE_DIRTY_FULL;
  } else if (dirty == GHOSTTY_RENDER_STATE_DIRTY_FALSE && !selection_dirty) {
    return NULL;
  }
  h->selection_dirty = false;

  uint16_t cols = 0;
  uint16_t rows = 0;
  (void)ghostty_render_state_get(h->render_state, GHOSTTY_RENDER_STATE_DATA_COLS, &cols);
  (void)ghostty_render_state_get(h->render_state, GHOSTTY_RENDER_STATE_DATA_ROWS, &rows);

  GhosttyRenderStateColors colors = GHOSTTY_INIT_SIZED(GhosttyRenderStateColors);
  (void)ghostty_render_state_get(h->render_state, GHOSTTY_RENDER_STATE_DATA_COLORS, &colors);

  GhosttyRenderStateCursor cursor = GHOSTTY_INIT_SIZED(GhosttyRenderStateCursor);
  (void)ghostty_render_state_get(h->render_state, GHOSTTY_RENDER_STATE_DATA_CURSOR, &cursor);

  GhosttyTerminalScreen active_screen = GHOSTTY_TERMINAL_SCREEN_PRIMARY;
  (void)ghostty_terminal_get(h->terminal, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &active_screen);

  GhosttyTerminalScrollbar scrollbar = {0, 0, 0};
  (void)ghostty_terminal_get(h->terminal, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &scrollbar);

  ByteBuf* out = &h->frame_buf;
  out->len = 0;

  uint8_t cursor_flags = 0;
  if (cursor.visible) cursor_flags |= (1u << 0);
  if (cursor.viewport_has_value) cursor_flags |= (1u << 1);
  if (cursor.blinking) cursor_flags |= (1u << 2);
  if (cursor.password_input) cursor_flags |= (1u << 3);
  if (cursor.wide_tail) cursor_flags |= (1u << 4);
  if (active_screen == GHOSTTY_TERMINAL_SCREEN_ALTERNATE) cursor_flags |= (1u << 5);
  if (h->bell_rung) cursor_flags |= (1u << 6);
  if (h->title_changed) cursor_flags |= (1u << 7);
  h->bell_rung = false;

  if (!bytebuf_u16_be(out, cols) ||
      !bytebuf_u16_be(out, rows) ||
      !bytebuf_u8(out, (uint8_t)dirty) ||
      !bytebuf_u32_be(out, rgb_to_argb(colors.foreground)) ||
      !bytebuf_u32_be(out, rgb_to_argb(colors.background)) ||
      !bytebuf_u32_be(out, colors.cursor_has_value ? rgb_to_argb(colors.cursor) : 0u) ||
      !bytebuf_u8(out, cursor_flags) ||
      !bytebuf_u8(out, (uint8_t)cursor.visual_style) ||
      !bytebuf_u16_be(out, cursor.viewport_has_value ? cursor.viewport_x : 0u) ||
      !bytebuf_u16_be(out, cursor.viewport_has_value ? cursor.viewport_y : 0u) ||
      !bytebuf_u32_be(out, (uint32_t)scrollbar.total) ||
      !bytebuf_u32_be(out, (uint32_t)scrollbar.offset) ||
      !bytebuf_u32_be(out, (uint32_t)scrollbar.len)) {
    return NULL;
  }

  // Selection snapshot (endpoint viewport positions + per-row selected column bounds).
  GhosttySelection active_sel;
  memset(&active_sel, 0, sizeof(active_sel));
  bool has_selection =
      (ghostty_terminal_get(h->terminal, GHOSTTY_TERMINAL_DATA_SELECTION, &active_sel) ==
       GHOSTTY_SUCCESS);
  if (!has_selection) {
    if (!bytebuf_u8(out, 0u)) return NULL;
  } else {
    GhosttySelection ordered_sel = active_sel;
    (void)ghostty_terminal_selection_ordered(h->terminal, &active_sel,
                                             GHOSTTY_SELECTION_ORDER_FORWARD, &ordered_sel);
    GhosttyPointCoordinate start_pt = {0, 0};
    GhosttyPointCoordinate end_pt = {0, 0};
    bool start_visible =
        (ghostty_terminal_point_from_grid_ref(h->terminal, &ordered_sel.start,
                                              GHOSTTY_POINT_TAG_VIEWPORT, &start_pt) ==
         GHOSTTY_SUCCESS);
    bool end_visible =
        (ghostty_terminal_point_from_grid_ref(h->terminal, &ordered_sel.end,
                                              GHOSTTY_POINT_TAG_VIEWPORT, &end_pt) ==
         GHOSTTY_SUCCESS);
    if (start_visible && start_pt.x > 0) {
      GhosttyCell start_cell = 0;
      GhosttyCellWide start_wide = GHOSTTY_CELL_WIDE_NARROW;
      if (ghostty_grid_ref_cell(&ordered_sel.start, &start_cell) == GHOSTTY_SUCCESS &&
          ghostty_cell_get(start_cell, GHOSTTY_CELL_DATA_WIDE, &start_wide) == GHOSTTY_SUCCESS &&
          start_wide == GHOSTTY_CELL_WIDE_SPACER_TAIL) {
        start_pt.x -= 1u;
      }
    }
    if (end_visible && (uint32_t)end_pt.x + 1u < (uint32_t)cols) {
      GhosttyCell end_cell = 0;
      GhosttyCellWide end_wide = GHOSTTY_CELL_WIDE_NARROW;
      if (ghostty_grid_ref_cell(&ordered_sel.end, &end_cell) == GHOSTTY_SUCCESS &&
          ghostty_cell_get(end_cell, GHOSTTY_CELL_DATA_WIDE, &end_wide) == GHOSTTY_SUCCESS &&
          end_wide == GHOSTTY_CELL_WIDE_WIDE) {
        end_pt.x += 1u;
      }
    }

    uint8_t sel_flags = 1u;
    if (start_visible) sel_flags |= (1u << 1);
    if (end_visible) sel_flags |= (1u << 2);

    if (!bytebuf_u8(out, sel_flags) ||
        !bytebuf_u16_be(out, start_visible ? start_pt.x : 0u) ||
        !bytebuf_u16_be(out, start_visible ? (uint16_t)start_pt.y : 0u) ||
        !bytebuf_u16_be(out, end_visible ? end_pt.x : 0u) ||
        !bytebuf_u16_be(out, end_visible ? (uint16_t)end_pt.y : 0u)) {
      return NULL;
    }

    size_t row_sel_count_pos = out->len;
    if (!bytebuf_u16_be(out, 0)) return NULL;

    uint16_t row_sel_count = 0;
    if (ghostty_render_state_get(
            h->render_state, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &h->row_iter) ==
        GHOSTTY_SUCCESS) {
      uint16_t sel_row_y = 0;
      while (ghostty_render_state_row_iterator_next(h->row_iter)) {
        GhosttyRenderStateRowSelection row_sel =
            GHOSTTY_INIT_SIZED(GhosttyRenderStateRowSelection);
        if (ghostty_render_state_row_get(
                h->row_iter, GHOSTTY_RENDER_STATE_ROW_DATA_SELECTION, &row_sel) ==
            GHOSTTY_SUCCESS) {
          if (!bytebuf_u16_be(out, sel_row_y) ||
              !bytebuf_u16_be(out, row_sel.start_x) ||
              !bytebuf_u16_be(out, row_sel.end_x)) {
            return NULL;
          }
          row_sel_count++;
        }
        sel_row_y++;
      }
    }
    out->data[row_sel_count_pos] = (uint8_t)(row_sel_count >> 8);
    out->data[row_sel_count_pos + 1] = (uint8_t)(row_sel_count & 0xFFu);
  }

  size_t dirty_count_pos = out->len;
  if (!bytebuf_u16_be(out, 0)) return NULL;

  if (ghostty_render_state_get(
          h->render_state, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &h->row_iter) !=
      GHOSTTY_SUCCESS) {
    return NULL;
  }

  uint16_t dirty_row_count = 0;
  uint16_t row_y = 0;
  bool use_all_rows = (dirty == GHOSTTY_RENDER_STATE_DIRTY_FULL);

  while (dirty != GHOSTTY_RENDER_STATE_DIRTY_FALSE) {
    if (use_all_rows) {
      if (!ghostty_render_state_row_iterator_next(h->row_iter)) break;
    } else {
      if (!ghostty_render_state_row_iterator_next_dirty(h->row_iter, &row_y)) break;
    }

    if (ghostty_render_state_row_get(
            h->row_iter, GHOSTTY_RENDER_STATE_ROW_DATA_CELLS, &h->row_cells) != GHOSTTY_SUCCESS) {
      if (use_all_rows) row_y++;
      continue;
    }

    uint8_t row_flags = 0u;
    GhosttyRow raw_row = 0;
    if (ghostty_render_state_row_get(
            h->row_iter, GHOSTTY_RENDER_STATE_ROW_DATA_RAW, &raw_row) == GHOSTTY_SUCCESS) {
      bool is_wrapped = false;
      bool is_wrap_cont = false;
      (void)ghostty_row_get(raw_row, GHOSTTY_ROW_DATA_WRAP, &is_wrapped);
      (void)ghostty_row_get(raw_row, GHOSTTY_ROW_DATA_WRAP_CONTINUATION, &is_wrap_cont);
      if (is_wrapped) row_flags |= (1u << 0);
      if (is_wrap_cont) row_flags |= (1u << 1);
    }

    if (!bytebuf_u16_be(out, row_y) || !bytebuf_u8(out, row_flags)) return NULL;
    size_t cell_count_pos = out->len;
    if (!bytebuf_u16_be(out, 0)) return NULL;

    uint16_t cell_count = 0;
    uint8_t utf8_tmp[64];

    while (ghostty_render_state_row_cells_next(h->row_cells)) {
      GhosttyCell raw_cell = 0;
      GhosttyCellWide wide = GHOSTTY_CELL_WIDE_NARROW;
      bool has_hyperlink = false;
      if (ghostty_render_state_row_cells_get(
              h->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW, &raw_cell) ==
          GHOSTTY_SUCCESS) {
        (void)ghostty_cell_get(raw_cell, GHOSTTY_CELL_DATA_WIDE, &wide);
        (void)ghostty_cell_get(raw_cell, GHOSTTY_CELL_DATA_HAS_HYPERLINK, &has_hyperlink);
      }

      GhosttyStyle style;
      ghostty_style_default(&style);
      bool has_styling = false;
      (void)ghostty_render_state_row_cells_get(
          h->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_HAS_STYLING, &has_styling);
      if (has_styling) {
        (void)ghostty_render_state_row_cells_get(
            h->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE, &style);
      }

      GhosttyColorRgb fg_rgb = colors.foreground;
      bool has_fg = (ghostty_render_state_row_cells_get(
                         h->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_FG_COLOR, &fg_rgb) ==
                     GHOSTTY_SUCCESS);
      if (!has_fg) fg_rgb = colors.foreground;

      GhosttyColorRgb bg_rgb = colors.background;
      bool has_bg = (ghostty_render_state_row_cells_get(
                         h->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR, &bg_rgb) ==
                     GHOSTTY_SUCCESS);

      if (style.flags & GHOSTTY_STYLE_FLAG_INVERSE) {
        GhosttyColorRgb orig_fg = fg_rgb;
        fg_rgb = has_bg ? bg_rgb : colors.background;
        bg_rgb = orig_fg;
        has_bg = true;
      }

      uint32_t fg_argb = rgb_to_argb(fg_rgb);
      uint32_t bg_argb = has_bg ? rgb_to_argb(bg_rgb) : 0u;

      GhosttyBuffer utf8_buf = {.ptr = utf8_tmp, .cap = sizeof(utf8_tmp), .len = 0};
      GhosttyResult ures = ghostty_render_state_row_cells_get(
          h->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_UTF8, &utf8_buf);
      size_t ulen = (ures == GHOSTTY_SUCCESS) ? utf8_buf.len : 0u;
      if (ulen > sizeof(utf8_tmp)) ulen = 0u;

      uint8_t wide_and_flags = ((uint8_t)wide & 0x03u) | (has_hyperlink ? 0x80u : 0u);

      if (!bytebuf_u32_be(out, fg_argb) ||
          !bytebuf_u32_be(out, bg_argb) ||
          !bytebuf_u16_be(out, style.flags) ||
          !bytebuf_u8(out, wide_and_flags) ||
          !bytebuf_u8(out, (uint8_t)ulen) ||
          !bytebuf_append(out, utf8_tmp, ulen)) {
        return NULL;
      }
      cell_count++;
    }

    out->data[cell_count_pos] = (uint8_t)(cell_count >> 8);
    out->data[cell_count_pos + 1] = (uint8_t)(cell_count & 0xFFu);
    dirty_row_count++;
    if (use_all_rows) row_y++;
  }

  out->data[dirty_count_pos] = (uint8_t)(dirty_row_count >> 8);
  out->data[dirty_count_pos + 1] = (uint8_t)(dirty_row_count & 0xFFu);

  (void)ghostty_render_state_clean(h->render_state);
  return bytes_to_jbytearray(env, out->data, out->len);
}
