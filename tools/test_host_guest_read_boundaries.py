"""Source-boundary guardrails; not a substitute for running Android account/UI tests."""
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1] / "android/app/src/main/kotlin/com/lladlam/melox"


class GuestReadBoundaryTest(unittest.TestCase):
    def test_bilibili_loader_does_not_choose_a_second_title_parser(self):
        source = (ROOT / "ui/player/MeloXProviderLyricsLoader.kt").read_text()
        call = source.split("val titleCandidates = ", 1)[1].split("Log.i(", 1)[0]
        self.assertIn("LegacyBilibiliLyricLookup", call)
        self.assertNotIn("extractTitleCandidates", call)
        adapter = (ROOT / "core/provider/bilibili/LegacyBilibiliLyricLookup.kt").read_text()
        self.assertIn("reviewedCapabilityRead(context, route, PluginCapability.LyricLookup)", adapter)
        self.assertIn(".orCompatibility { compatibility() }", adapter)
        self.assertNotIn("takeIf { current() && it.isNotEmpty()", adapter)

    def test_dispatcher_has_no_source_specific_dependency(self):
        dispatcher = (ROOT / "core/music/provider/ReviewedCapabilityRead.kt").read_text()
        self.assertNotIn("com.lladlam.melox.core.provider.", dispatcher)
        self.assertIn("capability !in plugin.manifest.capabilities", dispatcher)
        self.assertIn("registry[route.source] === plugin && route.approved(plugin.archiveDigest)", dispatcher)
