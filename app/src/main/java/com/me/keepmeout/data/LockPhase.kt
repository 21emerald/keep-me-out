package com.me.keepmeout.data

enum class LockPhase {
    IDLE,
    WARNING,
    LOCKED,
    GRACE,

    /**
     * The lock session has started, but the phone is left unlocked because a game is in
     * the foreground. Once the game leaves the foreground, a countdown runs and then the
     * phone is locked.
     */
    GAME_HOLD,
}
