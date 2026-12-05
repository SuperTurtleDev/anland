/* Bounded, strict JSON validation for the app-owned extra-key configuration. */
#ifndef AWL_KEYBOARD_CONFIG_H
#define AWL_KEYBOARD_CONFIG_H
/* 0 valid, 1 invalid JSON/schema, 2 too large, -1 out of memory. */
int awl_keyboard_config_validate(const char *json);
#endif
