package com.minavigatering.probe.transport

import com.minavigatering.probe.transport.WearAutoLaunchPolicy.Companion.ALREADY_LAUNCHED
import com.minavigatering.probe.transport.WearAutoLaunchPolicy.Companion.BRIDGE_OFF
import com.minavigatering.probe.transport.WearAutoLaunchPolicy.Companion.NO_NODE
import com.minavigatering.probe.transport.WearAutoLaunchPolicy.Companion.SETTING_OFF
import com.minavigatering.probe.transport.WearAutoLaunchDecision.Launch
import com.minavigatering.probe.transport.WearAutoLaunchDecision.Skip
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Host JVM test for the auto-launch policy (work order W-741).
 *
 * Every input below is built in this file: these are synthetic fixtures, not device readings, and
 * they prove nothing about a real band launch. Only the decision order and the session record
 * are pinned.
 */
class WearAutoLaunchPolicyTest {

    @Test
    fun `one launch per session, and onNavigationEnded reopens the session`() {
        val policy = WearAutoLaunchPolicy()

        assertLaunch(policy.onNavigationStarted(FULL_SATISFIED), "the first fully satisfied signal launches")
        assertSkip(
            ALREADY_LAUNCHED,
            policy.onNavigationStarted(FULL_SATISFIED),
            "a second signal in the same session must not launch again",
        )

        policy.onNavigationEnded()
        assertLaunch(policy.onNavigationStarted(FULL_SATISFIED), "a new session may launch again")
    }

    @Test
    fun `three skips fire in the fixed order and never record a launch`() {
        val policy = WearAutoLaunchPolicy()

        // SETTING_OFF first: every other condition fails here too.
        assertSkip(SETTING_OFF, policy.onNavigationStarted(WearAutoLaunchInput(false, false, false)))
        assertLaunch(policy.onNavigationStarted(FULL_SATISFIED), "SETTING_OFF must not record a launch")
        policy.onNavigationEnded()

        // BRIDGE_OFF with the node missing as well: the bridge check runs before the node check.
        assertSkip(BRIDGE_OFF, policy.onNavigationStarted(WearAutoLaunchInput(true, false, false)))
        assertLaunch(policy.onNavigationStarted(FULL_SATISFIED), "BRIDGE_OFF must not record a launch")
        policy.onNavigationEnded()

        assertSkip(NO_NODE, policy.onNavigationStarted(WearAutoLaunchInput(true, true, false)))
        assertLaunch(policy.onNavigationStarted(FULL_SATISFIED), "NO_NODE must not record a launch")

        assertSkip(ALREADY_LAUNCHED, policy.onNavigationStarted(FULL_SATISFIED))

        policy.onNavigationEnded()
        assertLaunch(policy.onNavigationStarted(FULL_SATISFIED), "onNavigationEnded clears the launch record")
    }

    private fun assertLaunch(decision: WearAutoLaunchDecision, message: String) {
        assertEquals(message, Launch, decision)
    }

    private fun assertSkip(reason: String, decision: WearAutoLaunchDecision, message: String? = null) {
        assertEquals(message ?: "expected Skip($reason)", Skip(reason), decision)
    }

    private companion object {
        /** Every condition satisfied: the only input that may launch. */
        val FULL_SATISFIED = WearAutoLaunchInput(true, true, true)
    }
}
