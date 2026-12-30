"""Dry-run the fixed SystemUI maintenance shell with mocked identity/OS commands."""
from pathlib import Path
import re
import subprocess
import unittest

SOURCE = Path(__file__).resolve().parents[1] / (
    "modules/xposed-clipboard/android/src/main/java/expo/modules/"
    "xposedclipboard/gboard/GboardSettingsModule.kt"
)
COMMAND = re.search(r'const val COMMAND = """(.*?)"""', SOURCE.read_text(), re.S).group(1)
COMMAND = COMMAND.replace("${'$'}", "$")


class SystemUiRestartTest(unittest.TestCase):
    def simulate(self, *, uid="0", known_uid=1000, lookup=0, pids="1234", signal=0,
                 packages="package:com.android.systemui uid:1000", package_exit=0):
        # Stub every external action; this never performs a real process signal.
        shell = f"""
id() {{ printf '%s\\n' '{uid}'; }}
cmd() {{ [ "$1 $2 $3 $4 $5 $6 $7" = 'package list packages -U --user 0 com.android.systemui' ] || exit 99; printf '%s\\n' '{packages}'; return {package_exit}; }}
pidof() {{ printf '%s\\n' '{pids}'; return {lookup}; }}
pgrep() {{ [ "$*" = '-f -x -u 1000 com[.]android[.]systemui' ] || exit 99; printf '%s\\n' '{pids}'; return {lookup}; }}
kill() {{ printf 'SIGNAL:%s\\n' "$*"; return {signal}; }}
target_user=0; target_uid={known_uid};
"""
        result = subprocess.run(["sh", "-c", shell + COMMAND], capture_output=True, text=True)
        return result.returncode, result.stdout

    def test_multiple_confirmed_targets(self):
        self.assertEqual(self.simulate(pids=" 1234  5678\n9012 "), (0, "SIGNAL:-TERM 1234 5678 9012\n"))

    def test_single_target(self):
        self.assertEqual(self.simulate(), (0, "SIGNAL:-TERM 1234\n"))

    def test_package_manager_fallback(self):
        self.assertEqual(self.simulate(known_uid=0), (0, "SIGNAL:-TERM 1234\n"))

    def test_wrong_user_uid(self):
        status, output = self.simulate(known_uid=0, packages="package:com.android.systemui uid:101000")
        self.assertEqual(status, 43)
        self.assertNotIn("SIGNAL:", output)

    def test_unrelated_package_not_selected(self):
        status, output = self.simulate(known_uid=0, packages="package:com.android.systemui.extra uid:1000")
        self.assertEqual(status, 43)
        self.assertNotIn("SIGNAL:", output)

    def test_invalid_pid_list_never_signals(self):
        for pids in ("1234 1", "0", "1234 other", "1234 *"):
            with self.subTest(pids=pids):
                self.assertEqual(self.simulate(pids=pids), (44, ""))

    def test_no_running_process(self):
        self.assertEqual(self.simulate(lookup=1, pids=""), (42, ""))

    def test_root_denied(self):
        self.assertEqual(self.simulate(uid="10000"), (41, ""))

    def test_signal_rejected(self):
        self.assertEqual(self.simulate(signal=1), (45, "SIGNAL:-TERM 1234\n"))


if __name__ == "__main__":
    unittest.main()
