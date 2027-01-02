package com.huangguo.mobile;

import java.util.IdentityHashMap;

/** 只在主线程读写。每次 setMedia 都用新的 Binding 实例标识这一代，换回同页也不复用。 */
final class VlcEventGate {
    enum Route { DROP, ACTIVE, WARM }

    static final class Binding {
        final int pos;
        final int session;
        private Object surface;
        private long initialTimestamp;
        private boolean vout;
        private boolean frame;

        private Binding(int pos, int session) {
            this.pos = pos;
            this.session = session;
        }

        void attach(Object token, long timestamp) {
            surface = token;
            initialTimestamp = timestamp;
            frame = false;
        }

        void outputReady() { vout = true; }

        boolean update(Object token, long timestamp) {
            if (!vout || surface == null || token != surface || timestamp == initialTimestamp || frame) return false;
            frame = true;
            return true;
        }

        boolean hasFrame(Object token) { return frame && token == surface; }
    }

    private final IdentityHashMap<Object, Binding> bindings = new IdentityHashMap<>();

    Binding bind(Object player, int pos, int session) {
        Binding binding = new Binding(pos, session);
        bindings.put(player, binding);
        return binding;
    }

    void forget(Object player) {
        bindings.remove(player);
    }

    boolean matches(Binding binding, Object player, int pos, int session) {
        return player != null && bindings.get(player) == binding
                && binding != null && binding.pos == pos && binding.session == session;
    }

    Route feedRoute(Binding binding, Object player, int claimed, int session,
                    Object active, int current, int warming, int warm) {
        if (claimed < 0 || !matches(binding, player, claimed, session)) return Route.DROP;
        // 等新页地址时 active 仍可能是上一页。旧页事件也不能当成预热错误处理。
        if (player == active) return claimed == current ? Route.ACTIVE : Route.DROP;
        return claimed == warming || claimed == warm ? Route.WARM : Route.DROP;
    }
}
