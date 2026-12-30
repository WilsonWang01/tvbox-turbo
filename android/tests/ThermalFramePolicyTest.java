package io.tvboxturbo;

public class ThermalFramePolicyTest {
    public static void main(String[] args) {
        // Smooth thermal ramp: <=72 -> 1000, 74 -> 600, 75 -> 400, 76 -> 200, >=77 -> 0, hysteresis back up.
        ThermalFramePolicy p = new ThermalFramePolicy(0, 1000, true, ThermalFramePolicy.THERMAL_SMOOTH, 75);
        p.updateSensors(3, 6, 72);
        assert p.thermalCapPermille == 1000 && !p.adaptHot;
        p.updateSensors(3, 6, 74);
        assert p.thermalCapPermille == 600 && !p.adaptHot;
        p.updateSensors(3, 6, 75);
        assert p.thermalCapPermille == 400 && !p.adaptHot;
        p.updateSensors(3, 6, 76);
        assert p.thermalCapPermille == 200 && !p.adaptHot;
        p.updateSensors(3, 6, 77);
        assert p.thermalCapPermille == 0 && p.adaptHot;
        p.updateSensors(3, 6, 74);
        assert p.thermalCapPermille == 400;
        p.updateSensors(3, 6, 73);
        assert p.thermalCapPermille == 600;
        p.updateSensors(3, 6, 72);
        assert p.thermalCapPermille == 1000;

        // Legacy binary cliff at 74C -> 0 until <=69C.
        ThermalFramePolicy leg = new ThermalFramePolicy(0, 1000, true, ThermalFramePolicy.THERMAL_LEGACY_CLIFF, 75);
        leg.updateSensors(3, 6, 74);
        assert leg.thermalCapPermille == 0 && leg.adaptHot;
        leg.updateSensors(3, 6, 70);
        assert leg.thermalCapPermille == 0;
        leg.updateSensors(3, 6, 69);
        assert leg.thermalCapPermille == 1000 && !leg.adaptHot;

        // GPU burst gating: respects 4K2K cap (maxPp < 3) and hot ceiling (75C) with 71C rearm.
        ThermalFramePolicy g = new ThermalFramePolicy(0, 1000, true, ThermalFramePolicy.THERMAL_SMOOTH, 75);
        assert !g.shouldKickGpu(500L, 1, 0, 65, true, true);
        assert !g.shouldKickGpu(600L, 1, -1, 65, true, true);
        assert !g.shouldKickGpu(1000L, 1, 2, 65, true, true);
        assert g.cap4k2k;
        assert !g.shouldKickGpu(2000L, 1, 6, 75, true, true);
        assert g.hot;
        assert !g.shouldKickGpu(3000L, 1, 6, 72, true, true);
        assert g.shouldKickGpu(4000L, 1, 6, 71, true, true);
        assert !g.hot && g.kickAttempts == 1;

        // onSeek resets adaptive keep and streaks.
        p.updateKeep(16, 0, 8, 0, 3);
        p.updateKeep(16, 0, 8, 0, 3);
        assert p.keepPermille == 200;
        p.onSeek();
        assert p.keepPermille == 0 && p.goodKeepStreak == 0 && p.lowPpStreak == 0;

        // Anti-panic lead clamp.
        assert ThermalFramePolicy.clampLead(0.0, 30.0, 12) == 1.5;
        assert ThermalFramePolicy.clampLead(10.0, 10.0, 12) == 7.5;

        System.out.println("ThermalFramePolicyTest passed");
    }
}
