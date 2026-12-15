#!/usr/bin/env python3
"""Validate the live wake-lock probe without an Android device."""
import unittest

from emulator_ui_smoke import active_agent_wake_lock_from_dump


class WakeLockProbeTests(unittest.TestCase):
    def test_released_tag_in_history_is_not_live(self):
        dump = """Power Manager State:
Wake Locks: size=1
  DOZE_WAKE_LOCK 'dream:doze' ACQ=-1s (uid=1000 pid=42)
Suspend Blockers: size=4
Wake Lock Log:
  12:00 ACQ PARTIAL_WAKE_LOCK 'gf:agent-session'
  12:01 REL PARTIAL_WAKE_LOCK 'gf:agent-session'
"""
        self.assertFalse(active_agent_wake_lock_from_dump(dump))

    def test_live_agent_partial_lock_is_detected(self):
        dump = """Wake Locks: size=2
  PARTIAL_WAKE_LOCK 'other' ACQ=-5s (uid=12)
  PARTIAL_WAKE_LOCK 'gf:agent-session' ACQ=-1s (uid=13)
Suspend Blockers: size=4
Wake Lock Log:
"""
        self.assertTrue(active_agent_wake_lock_from_dump(dump))

    def test_empty_live_section_ignores_history(self):
        dump = """Wake Locks: size=0
Suspend Blockers: size=4
Wake Lock Log:
  PARTIAL_WAKE_LOCK 'gf:agent-session'
"""
        self.assertFalse(active_agent_wake_lock_from_dump(dump))

    def test_missing_or_incomplete_section_is_inconclusive(self):
        for dump in ("Power Manager State", "Wake Locks: size=0\nWake Lock Log:\n",
                     "Wake Locks: size=1\nSuspend Blockers: size=4\n"):
            with self.subTest(dump=dump), self.assertRaises(AssertionError):
                active_agent_wake_lock_from_dump(dump)


if __name__ == "__main__":
    unittest.main()
