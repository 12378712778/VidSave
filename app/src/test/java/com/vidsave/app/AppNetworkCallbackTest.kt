package com.vidsave.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppNetworkCallbackTest {

    @Test
    fun firstOnAvailable_doesNotTriggerPoolEviction() {
        val tracker = NetworkSwitchTracker<String>()

        assertFalse("首次注册 onAvailable 不应触发清池", tracker.onAvailable("net1"))
        assertEquals("net1", tracker.activeNetwork)
    }

    @Test
    fun repeatedOnAvailableSameNetwork_doesNotTriggerPoolEviction() {
        val tracker = NetworkSwitchTracker<String>()

        assertFalse(tracker.onAvailable("net1"))
        assertFalse("同一网络重复 onAvailable 不应误清连接池", tracker.onAvailable("net1"))
        assertEquals("net1", tracker.activeNetwork)
    }

    @Test
    fun switchToNewNetwork_triggersPoolEviction() {
        val tracker = NetworkSwitchTracker<String>()

        assertFalse(tracker.onAvailable("net1"))
        assertTrue("切换到新网络应触发清池", tracker.onAvailable("net2"))
        assertEquals("net2", tracker.activeNetwork)
    }

    @Test
    fun onLostInactiveNetwork_doesNotTriggerPoolEvictionOrClearActive() {
        val tracker = NetworkSwitchTracker<String>()

        assertFalse(tracker.onAvailable("net1"))
        assertTrue(tracker.onAvailable("net2"))
        assertFalse("丢失非活跃网络不应误清连接池", tracker.onLost("net1"))
        assertEquals("活跃网络应保持为 net2", "net2", tracker.activeNetwork)
    }

    @Test
    fun onLostActiveNetwork_triggersPoolEvictionAndSubsequentAvailableDoesNotEvict() {
        val tracker = NetworkSwitchTracker<String>()

        assertFalse(tracker.onAvailable("net1"))
        assertTrue(tracker.onAvailable("net2"))
        assertTrue("丢失当前活跃网络应触发清池", tracker.onLost("net2"))
        assertNull("活跃网络丢失后状态应置空", tracker.activeNetwork)

        assertFalse("清空后新网络上线不应误清连接池", tracker.onAvailable("net3"))
        assertEquals("net3", tracker.activeNetwork)
    }

    @Test
    fun onLostWhenNoActiveNetwork_doesNotTriggerPoolEviction() {
        val tracker = NetworkSwitchTracker<String>()

        assertFalse("无活跃网络时 onLost 不应触发清池", tracker.onLost("net1"))
        assertNull(tracker.activeNetwork)
    }
}
