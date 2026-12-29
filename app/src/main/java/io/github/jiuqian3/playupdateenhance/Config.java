package io.github.jiuqian3.playupdateenhance;

/** Shared keys between the settings UI and the hook running inside Play. */
final class Config {
    static final String GROUP = "config";
    static final String KEY_BLOCK_UPDATE_CHECK = "block_update_check";
    static final String KEY_BLOCK_SELF_UPDATE = "block_self_update";
    static final String KEY_BLOCKED = "blocked_packages";

    static final boolean DEFAULT_BLOCK_UPDATE_CHECK = true;
    static final boolean DEFAULT_BLOCK_SELF_UPDATE = false;

    private Config() {}
}
