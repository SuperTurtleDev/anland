#pragma once
#include <stdint.h>
/* DRM words are little-endian bit layouts, not Android PixelFormat names. */
struct awl_anw_format { uint32_t fourcc; int hal; };
static const struct awl_anw_format awl_anw_formats[] = {
    {0x34325241u, 5},  /* AR24 -> BGRA_8888 */
    {0x34324241u, 1},  /* AB24 -> RGBA_8888 */
    {0x34324258u, 2},  /* XB24 -> RGBX_8888 */
    {0x30334241u, 43}, /* AB30 -> RGBA_1010102 */
};
#define AWL_ANW_FORMAT_COUNT 4
