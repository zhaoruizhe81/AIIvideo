package com.huangguo.mobile;

import static com.huangguo.mobile.VlcEventGate.Route.ACTIVE;
import static com.huangguo.mobile.VlcEventGate.Route.DROP;
import static com.huangguo.mobile.VlcEventGate.Route.WARM;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VlcEventGateTest {
    private final VlcEventGate gate = new VlcEventGate();
    private final Object a = new Object();
    private final Object b = new Object();

    @Test public void 首帧须有本次装载的输出和新纹理且表面重建后重新等待() {
        VlcEventGate.Binding binding = gate.bind(a, 0, 1);
        Object old = new Object(), fresh = new Object();
        binding.attach(old, 123);
        assertFalse(binding.update(old, 124));
        binding.outputReady();
        assertFalse(binding.update(old, 123));
        assertFalse(binding.update(fresh, 124));
        assertTrue(binding.update(old, 124));
        assertFalse(binding.update(old, 125));
        assertTrue(binding.hasFrame(old));
        binding.attach(fresh, 125);
        assertFalse(binding.hasFrame(old));
        assertFalse(binding.hasFrame(fresh));
        assertFalse(binding.update(old, 130));
        assertTrue(binding.update(fresh, 126));
        VlcEventGate.Binding replacement = gate.bind(a, 0, 1);
        replacement.attach(fresh, 126);
        assertFalse(replacement.hasFrame(fresh));
        assertFalse(replacement.update(fresh, 127));
    }

    @Test public void 快滑等地址时旧播放器仍为活动实例也不得驱动新页() {
        VlcEventGate.Binding old = gate.bind(a, 0, 1);
        assertEquals(ACTIVE, gate.feedRoute(old, a, 0, 1, a, 0, -1, -1));
        assertEquals(DROP, gate.feedRoute(old, a, 0, 1, a, 1, -1, -1));
        assertEquals(DROP, gate.feedRoute(old, a, 2, 1, a, 2, -1, -1));
        assertEquals(DROP, gate.feedRoute(old, a, 0, 1, b, 1, -1, -1));
    }

    @Test public void 同页换线和同槽回滑都不复活旧事件() {
        VlcEventGate.Binding first = gate.bind(a, 0, 1);
        VlcEventGate.Binding retry = gate.bind(a, 0, 1);
        assertEquals(DROP, gate.feedRoute(first, a, 0, 1, a, 0, -1, -1));
        assertEquals(ACTIVE, gate.feedRoute(retry, a, 0, 1, a, 0, -1, -1));
        gate.bind(a, 2, 1);
        VlcEventGate.Binding back = gate.bind(a, 0, 1);
        assertEquals(DROP, gate.feedRoute(retry, a, 0, 1, a, 0, -1, -1));
        assertEquals(ACTIVE, gate.feedRoute(back, a, 0, 1, a, 0, -1, -1));
    }

    @Test public void 预热首帧和就绪后错误走预热分支且转正后正常分派() {
        VlcEventGate.Binding current = gate.bind(a, 0, 1);
        VlcEventGate.Binding next = gate.bind(b, 1, 1);
        assertEquals(ACTIVE, gate.feedRoute(current, a, 0, 1, a, 0, 1, -1));
        assertEquals(WARM, gate.feedRoute(next, b, 1, 1, a, 0, 1, -1));
        assertEquals(WARM, gate.feedRoute(next, b, 1, 1, a, 0, -1, 1));
        assertEquals(ACTIVE, gate.feedRoute(next, b, 1, 1, b, 1, -1, -1));
    }

    @Test public void 同页再次预热不受上次超时和错误影响() {
        VlcEventGate.Binding old = gate.bind(b, 1, 1);
        VlcEventGate.Binding next = gate.bind(b, 1, 1);
        assertFalse(gate.matches(old, b, 1, 1));
        assertEquals(DROP, gate.feedRoute(old, b, 1, 1, a, 0, 1, -1));
        assertEquals(WARM, gate.feedRoute(next, b, 1, 1, a, 0, 1, -1));
    }

    @Test public void 单集切换会话及释放重建后仅新实例生效() {
        VlcEventGate.Binding old = gate.bind(a, 0, 1);
        assertFalse(gate.matches(old, a, 0, 2));
        assertFalse(gate.matches(old, a, 1, 1));
        gate.forget(a);
        assertFalse(gate.matches(old, a, 0, 1));
        VlcEventGate.Binding fresh = gate.bind(b, 0, 2);
        assertFalse(gate.matches(old, b, 0, 2));
        assertFalse(gate.matches(fresh, a, 0, 2));
        assertTrue(gate.matches(fresh, b, 0, 2));
    }

    @Test public void 单集超时和报错竞争同一条线路时旧回调不能跳过备选() {
        VlcSession session = new VlcSession();
        session.accept(0, "main", new String[]{"a", "b"}, System.currentTimeMillis());
        VlcEventGate.Binding first = gate.bind(a, 0, session.generation());
        assertTrue(gate.matches(first, a, 0, session.generation()));
        gate.forget(a);
        assertFalse(gate.matches(first, a, 0, session.generation()));
        assertEquals("a", session.failOver(0));
        VlcEventGate.Binding retry = gate.bind(a, 0, session.generation());
        assertFalse(gate.matches(first, a, 0, session.generation()));
        assertTrue(gate.matches(retry, a, 0, session.generation()));
        session.reset();
        assertFalse(gate.matches(retry, a, 0, session.generation()));
    }
}
