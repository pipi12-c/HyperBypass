package dev.bypass.hyper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {

    @Test fun smartChgMatchesValuesSeenOnRealDevices() {
        assertEquals("0x500011", SmartMode.ALWAYS.on(80))
        assertEquals("0x500003", SmartMode.NAVIGATION.on(80))
        assertEquals("0x340003", SmartMode.NAVIGATION.on(52))
        assertEquals("0x10", SmartMode.ALWAYS.off)
        assertEquals("0x2", SmartMode.NAVIGATION.off)
        assertThrows(IllegalArgumentException::class.java) { SmartMode.ALWAYS.on(0) }
        assertThrows(IllegalArgumentException::class.java) { SmartMode.ALWAYS.on(101) }
    }

    @Test fun smartModesFollowDeclaredCapabilityBits() {
        assertEquals(listOf(SmartMode.NAVIGATION), SmartMode.supported("6"))
        assertEquals(listOf(SmartMode.ALWAYS), SmartMode.supported("16"))
        assertEquals(listOf(SmartMode.ALWAYS, SmartMode.NAVIGATION), SmartMode.supported("0x12"))
        for (s in listOf(null, "", "0", "4", "abc")) assertTrue(SmartMode.supported(s).isEmpty())
    }

    private val charging = List(5) { -2_274_000L }

    @Test fun currentVerdicts() {
        assertEquals(Flow.BYPASS, CurrentJudge.judge(charging, listOf(0, -40_000, 12_000), false))
        assertEquals(Flow.CHARGING, CurrentJudge.judge(charging, listOf(-1_900_000), false))
        assertEquals(Flow.DISCHARGING, CurrentJudge.judge(charging, listOf(460_000), false))
        // 有的机型充电为正
        assertEquals(Flow.CHARGING, CurrentJudge.judge(List(5) { 2_000_000L }, listOf(1_500_000), false))
        assertEquals(Flow.UNKNOWN, CurrentJudge.judge(charging, emptyList(), true))
        assertEquals(Flow.UNKNOWN, CurrentJudge.judge(emptyList(), listOf(900_000), true))
    }

    @Test fun milliampReadingsAreNotMistakenForBypass() {
        val mA = List(5) { 3_000L }
        assertEquals(Flow.UNKNOWN, CurrentJudge.judge(mA, listOf(2_900), false))
        assertEquals(Flow.BYPASS, CurrentJudge.judge(mA, listOf(20), false))
        assertEquals(Flow.UNKNOWN, CurrentJudge.judge(emptyList(), listOf(2_900), false))
    }

    @Test fun idleBaselineIsNotProof() {
        assertTrue(CurrentJudge.alreadyIdle(List(5) { 10_000L }, true))
        assertFalse(CurrentJudge.alreadyIdle(charging, false))
        assertFalse(CurrentJudge.alreadyIdle(List(5) { 3_000L }, false))
    }

    private fun caps(
        os: Int? = 3, smart: List<SmartMode> = emptyList(), hal: Boolean = false,
        node: Boolean = false, mca: Boolean = false, custom: CustomKey? = null,
        slow: Boolean = false, side: SideRoad? = null,
    ) = Caps(2000, os, null, smart, "", hal, null, node, null, mca, null, custom, slow, side)

    private fun plan(c: Caps, soc: Int = 50, level: Int = soc) = Planner.plan(c, soc, level)

    @Test fun planUsesOnlyWhatTheDeviceOffers() {
        val key = CustomKey("system", "x", "1", null)
        assertEquals(listOf(Attempt(Channel.PROTECT)), plan(caps()))
        assertEquals(emptyList<Attempt>(), plan(caps(os = 2)))
        assertEquals(
            listOf(
                Attempt(Channel.HAL, SmartMode.ALWAYS), Attempt(Channel.HAL, SmartMode.NAVIGATION),
                Attempt(Channel.PROTECT),
            ),
            plan(caps(os = 4, smart = SmartMode.entries, hal = true)),
        )
        assertEquals(
            listOf(Channel.CUSTOM, Channel.HAL, Channel.SMART_NODE, Channel.MCA_NODE, Channel.PROTECT),
            plan(caps(4, listOf(SmartMode.ALWAYS), true, true, true, key)).map { it.channel },
        )
        // 没有声明能力位就不写 smart_chg
        assertEquals(listOf(Channel.PROTECT), plan(caps(hal = true, node = true)).map { it.channel })
    }

    private val k90 = SideRoad.parse("1,40,18,19,20,25,75,501,700,702")!!

    @Test fun sideRoadConfigFromRealDevice() {
        assertEquals(40, k90.minLevel)
        assertTrue(k90.matches(19))
        assertFalse(k90.matches(0))
        assertFalse(k90.matches(-1))
        assertTrue(SideRoad.parse("1,40")!!.matches(0)) // 没列场景 = 不限
        for (s in listOf(null, "", "1", "1,x")) assertEquals(null, SideRoad.parse(s))
    }

    @Test fun protectionTakesOverAtEightyPercent() {
        val c = caps(os = 4, side = k90, slow = true)
        assertEquals(
            listOf(Channel.GAME_SLOW, Channel.SIDE_ROAD, Channel.PROTECT), plan(c, 79).map { it.channel },
        )
        assertEquals(Channel.PROTECT, plan(c, 80).first().channel)
        // 还没充到目标电量时，不能用一写就生效的官方旁路
        assertEquals(listOf(Channel.PROTECT), plan(c, 50, 80).map { it.channel })
        assertTrue(SmartMode.slowCharge("1024"))
        assertFalse(SmartMode.slowCharge("790"))
    }

    @Test fun limitedNeedsAClearDropFromBaseline() {
        // K90 实测：6.5 A → 0.99 A
        val fast = List(5) { -6_500_000L }
        assertEquals(Flow.LIMITED, CurrentJudge.judgeLimited(fast, listOf(-993_000), true))
        assertEquals(Flow.CHARGING, CurrentJudge.judgeLimited(fast, listOf(-2_700_000), true))
        assertEquals(Flow.BYPASS, CurrentJudge.judgeLimited(fast, listOf(0), true))
        // 电脑 USB 供电本来就只有 0.6 A，看不出差别
        assertEquals(Flow.UNKNOWN, CurrentJudge.judgeLimited(List(5) { -620_000L }, listOf(-600_000), true))
    }

    @Test fun fakeLevelOnlyWhenAllowedAndSafe() {
        assertEquals(41, Planner.fakeLevel(40, 25, true, false))
        assertEquals(41, Planner.fakeLevel(40, 10, true, false))
        assertEquals(null, Planner.fakeLevel(40, 9, true, false))
        assertEquals(null, Planner.fakeLevel(40, 40, true, false))
        assertEquals(null, Planner.fakeLevel(40, 25, false, false))
        assertEquals(null, Planner.fakeLevel(40, 25, true, true))
    }

    @Test fun thresholds() {
        assertTrue(Planner.effectiveNow(Channel.SIDE_ROAD, 30, 30))
        assertFalse(Planner.effectiveNow(Channel.PROTECT, 79, 50))
        assertTrue(Planner.effectiveNow(Channel.PROTECT, 80, 100))
        assertTrue(Planner.effectiveNow(Channel.HAL, 52, 52))
        assertFalse(Planner.effectiveNow(Channel.MCA_NODE, 52, 60))
    }

    @Test fun releaseKeepsUsersOwnProtection() {
        assertEquals("0x500011", Planner.smartRelease(SmartMode.ALWAYS, "2"))
        assertEquals("0x10", Planner.smartRelease(SmartMode.ALWAYS, "0"))
        assertEquals("0x10", Planner.smartRelease(SmartMode.ALWAYS, null))
        assertEquals("0x2", Planner.smartRelease(SmartMode.NAVIGATION, "2"))
    }

    @Test fun settingsDiffFindsSwitches() {
        val before = SettingsDiff.parse("a=1\nbypass_x=0\nsame=5\ngone=1\nlong=1\nnoise\n")
        val after = SettingsDiff.parse("a=1\nbypass_x=1\nsame=5\nnew=\nlong=${"9".repeat(99)}\n")
        val d = SettingsDiff.diff("system", before, after)
        assertEquals(listOf("bypass_x", "gone", "new"), d.map { it.key })
        assertTrue(d[0].related)
        assertEquals(null, d[1].new)
        assertEquals("", d[2].new)
        assertEquals(d, d.map { SettingChange.decode(it.encode()) })
    }

    @Test fun customKeyRoundTrip() {
        for (k in listOf(CustomKey("secure", "k", "1", null), CustomKey("global", "k", "", "-")))
            assertEquals(k, CustomKey.decode(k.encode()))
        assertEquals(null, CustomKey.decode(null))
        assertEquals(null, CustomKey.decode("bad"))
    }
}
