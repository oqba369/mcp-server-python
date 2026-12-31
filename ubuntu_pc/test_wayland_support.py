#!/usr/bin/env python3
"""Fast regression checks for display-session selection and Wayland key mapping."""
import os
import unittest
from unittest.mock import patch

import pc_agent
from wayland_portal import _keysym


class DesktopBackendTests(unittest.TestCase):
    def test_gnome_wayland_prefers_portal_backend(self):
        with patch.dict(os.environ, {
            "XDG_SESSION_TYPE": "wayland",
            "XDG_CURRENT_DESKTOP": "ubuntu:GNOME",
            "WAYLAND_DISPLAY": "wayland-0",
            "DISPLAY": ":0",
        }, clear=False):
            self.assertEqual(pc_agent.desktop_backend(), "wayland")
            self.assertEqual(pc_agent.desktop_session_label(), "Ubuntu GNOME · Wayland")

    def test_x11_fallback_when_no_wayland_session(self):
        with patch.dict(os.environ, {
            "XDG_SESSION_TYPE": "x11",
            "XDG_CURRENT_DESKTOP": "XFCE",
            "WAYLAND_DISPLAY": "",
            "DISPLAY": ":0",
        }, clear=False):
            self.assertEqual(pc_agent.desktop_backend(), "x11")
            self.assertEqual(pc_agent.desktop_session_label(), "XFCE · X11")

    def test_missing_graphical_session_is_reported(self):
        with patch.dict(os.environ, {
            "XDG_SESSION_TYPE": "",
            "WAYLAND_DISPLAY": "",
            "DISPLAY": "",
        }, clear=False):
            self.assertEqual(pc_agent.desktop_backend(), "none")

    def test_wayland_unicode_keysym_mapping(self):
        self.assertEqual(_keysym("a"), ord("a"))
        self.assertEqual(_keysym("é"), ord("é"))  # Latin-1 keysyms use the direct 0x00–0xff range.
        self.assertEqual(_keysym("€"), 0x01000000 | ord("€"))  # Other Unicode uses X11 Unicode keysyms.
        self.assertEqual(_keysym("f1"), 0xFFBE)


if __name__ == "__main__":
    unittest.main(verbosity=2)
