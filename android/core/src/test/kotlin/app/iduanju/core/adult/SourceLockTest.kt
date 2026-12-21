package app.iduanju.core.adult

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** U15 隐藏片源锁状态机单测（对标 iOS `SourceGate` 的 lock / unlock / relock）。 */
class SourceLockTest {

    @Test fun `lock off starts unlocked`() {
        val s = SourceLockState.initial(lockEnabled = false)
        assertTrue(s.unlocked)
        assertTrue(s.adultVisible(adultOn = true))
        assertFalse(s.needsAuthToTurnOff)
    }

    @Test fun `lock on starts locked on cold start`() {
        val s = SourceLockState.initial(lockEnabled = true)
        assertFalse(s.unlocked)
        assertFalse(s.adultVisible(adultOn = true))
        assertTrue(s.needsAuthToTurnOff)
    }

    @Test fun `adult switch off stays hidden even after unlock`() {
        val s = SourceLockState.initial(lockEnabled = true).unlock()
        assertFalse(s.adultVisible(adultOn = false))
        assertTrue(s.adultVisible(adultOn = true))
    }

    @Test fun `setLock on unlocks immediately`() {
        val s = SourceLockState.initial(lockEnabled = false).setLock(true)
        assertTrue(s.lockEnabled)
        assertTrue(s.unlocked)
        assertTrue(s.adultVisible(adultOn = true))
    }

    @Test fun `setLock off clears the lock and unlocks`() {
        val s = SourceLockState.initial(lockEnabled = true).setLock(false)
        assertFalse(s.lockEnabled)
        assertTrue(s.unlocked)
        assertFalse(s.needsAuthToTurnOff)
    }

    @Test fun `relock locks again only when lock is on`() {
        val locked = SourceLockState.initial(lockEnabled = true).unlock().relock()
        assertFalse(locked.unlocked)
        assertFalse(locked.adultVisible(adultOn = true))
        val unlocked = SourceLockState.initial(lockEnabled = false).relock()
        assertTrue(unlocked.unlocked)
    }

    @Test fun `unlock after relock restores visibility`() {
        val s = SourceLockState.initial(lockEnabled = true).unlock().relock().unlock()
        assertTrue(s.unlocked)
        assertTrue(s.adultVisible(adultOn = true))
    }

    @Test fun `turning off while unlocked needs no auth`() {
        val s = SourceLockState.initial(lockEnabled = true).unlock()
        assertFalse(s.needsAuthToTurnOff)
    }

    @Test fun `relock is idempotent`() {
        val s = SourceLockState.initial(lockEnabled = true).relock().relock()
        assertFalse(s.unlocked)
        assertTrue(s.lockEnabled)
    }

    @Test fun `unlock is idempotent and does not touch lockEnabled`() {
        val s = SourceLockState.initial(lockEnabled = true).unlock().unlock()
        assertTrue(s.lockEnabled)
        assertTrue(s.unlocked)
    }
}
