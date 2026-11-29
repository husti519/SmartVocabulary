import json
import os
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import Mock, patch

from PySide6.QtWidgets import QApplication

from src.ui.auth_view import LoginView
from src.utils.config_manager import ConfigManager


class RememberedEmailTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
        cls.app = QApplication.instance() or QApplication([])

    def setUp(self):
        directory = self.enterContext(TemporaryDirectory())
        self.config = Path(directory) / "config.json"
        self.config.write_text(json.dumps({"remembered_email": "old@example.invalid"}), encoding="utf-8")
        self.enterContext(patch.object(ConfigManager, "CONFIG_FILE", str(self.config)))
        self.enterContext(patch.object(ConfigManager, "_config_cache", None))
        self.login = LoginView()

    def complete_login(self, email, remember):
        self.login.loading_dialog = Mock()
        self.login.email_input.setText(email)
        self.login.remember_checkbox.setChecked(remember)
        self.login.on_login_finished(SimpleNamespace(user=object()))

    def assert_reloaded_email_after_sort_change(self, expected):
        ConfigManager.save_sort_preference("mysets", 2)
        saved = json.loads(self.config.read_text(encoding="utf-8"))
        self.assertEqual(saved, {"remembered_email": expected, "mysets_sort_index": 2})

        with patch.object(ConfigManager, "_config_cache", None):
            reopened_login = LoginView()
            self.assertEqual(reopened_login.email_input.text(), expected)
            self.assertEqual(reopened_login.remember_checkbox.isChecked(), bool(expected))

    def test_updated_email_survives_sort_change(self):
        self.assertEqual(self.login.email_input.text(), "old@example.invalid")
        self.assertTrue(self.login.remember_checkbox.isChecked())
        self.complete_login("new@example.invalid", remember=True)
        self.assert_reloaded_email_after_sort_change("new@example.invalid")

    def test_forgotten_email_does_not_reappear_after_sort_change(self):
        self.complete_login("old@example.invalid", remember=False)
        self.assert_reloaded_email_after_sort_change("")
