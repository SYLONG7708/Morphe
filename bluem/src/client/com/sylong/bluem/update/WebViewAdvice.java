package com.sylong.bluem.update;

/** Playback capability is the trigger. A model number or a version alone never requires replacement. */
public final class WebViewAdvice {
    public enum State { UNKNOWN, CHECKING, READY, LIMITED, RETRY }
    public enum Route { NONE, PLAY, SYSTEM }
    private WebViewAdvice() {}

    public static State result(boolean providerKnown, boolean basic, boolean tested, boolean large) {
        if (!providerKnown) return State.UNKNOWN;
        if (!basic) return State.LIMITED;
        if (!tested) return State.CHECKING;
        return large ? State.READY : State.LIMITED;
    }
    public static boolean suggest(State state, boolean allowed, boolean playing) {
        return allowed && !playing && state == State.LIMITED;
    }
    public static Route route(State state, boolean allowed, boolean playing, String checkedId,
            String activeId, String pkg) {
        if (!suggest(state, allowed, playing) || checkedId == null || checkedId.isEmpty()
                || !checkedId.equals(activeId) || pkg == null || pkg.isEmpty()
                || !checkedId.startsWith(pkg + "/")) return Route.NONE;
        if ("com.google.android.webview".equals(pkg) || "com.android.chrome".equals(pkg)) return Route.PLAY;
        return Route.SYSTEM;
    }
}
