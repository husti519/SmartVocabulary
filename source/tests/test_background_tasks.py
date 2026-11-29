import os
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
from types import SimpleNamespace
from unittest.mock import patch

from PySide6.QtCore import QThread
from PySide6.QtTest import QTest
from PySide6.QtWidgets import QApplication, QMessageBox

from src.ui.main_window import MainWindow
from src.ui.my_sets_view import WordSearchResultWidget
from src.utils.config_manager import ConfigManager


class BackgroundTaskTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
        cls.app = QApplication.instance() or QApplication([])
        cls.app.setQuitOnLastWindowClosed(False)

    def setUp(self):
        cache = self.enterContext(TemporaryDirectory())
        self.cache = Path(cache)
        self.enterContext(patch.object(ConfigManager, "_config_cache", {}))
        self.enterContext(patch("src.backend.tts.get_external_path", return_value=cache))
        self.window = MainWindow()
        self.window.show()
        self.addCleanup(self.close_window)

    def wait_for(self, predicate):
        for _ in range(250):
            if predicate():
                return
            QTest.qWait(20)
        self.fail("Timed out waiting for a Qt callback")

    def close_window(self):
        self.window.close()
        self.wait_for(lambda: not self.window.background_tasks_running())
        self.wait_for(lambda: not self.window.isVisible())

    def gated_task(self, result):
        started, release = Event(), Event()
        self.addCleanup(release.set)

        def run():
            self.assertNotEqual(QThread.currentThread(), self.app.thread())
            started.set()
            if not release.wait(4):
                raise TimeoutError("The UI did not release the worker")
            return result

        return started, release, run

    def test_search_ignores_old_results_and_skips_replaced_queries(self):
        view = self.window.my_sets_view
        self.window.stacked_widget.setCurrentWidget(view)
        started, release, run = self.gated_task([{"word": "old"}])
        calls = []

        def search(query):
            calls.append(query)
            return run() if query == "old" else [{"word": query}]

        view.db = SimpleNamespace(search_words=search)
        view.search_mode.setCurrentIndex(1)
        for query in ("old", "replaced", "current"):
            view.search_input.setText(query)
            view.perform_search()
            if query == "old":
                self.wait_for(started.is_set)
        self.assertEqual(calls, ["old"])
        release.set()
        self.wait_for(lambda: view.word_search_worker is None)
        result = view.word_results_layout.itemAt(0).widget()
        self.assertIsInstance(result, WordSearchResultWidget)
        self.assertEqual(result.word, "current")
        self.assertEqual(calls, ["old", "current"])

    def test_leaving_study_caches_audio_without_late_playback(self):
        view = self.window.study_view
        view.load_cards([{"id": "a", "word": "apple", "definition": "fruit"}])
        self.window.stacked_widget.setCurrentWidget(view)
        started, release, run = self.gated_task([b"audio"])
        fake_audio = SimpleNamespace(stream=lambda: iter(run()))
        with (
            patch("src.backend.tts.gTTS", return_value=fake_audio) as generate,
            patch.object(self.window.tts, "play_audio") as play_audio,
        ):
            view.play_current_tts()
            self.wait_for(started.is_set)
            self.window.show_settings()
            release.set()
            self.wait_for(lambda: self.window.tts.worker is None)
            play_audio.assert_not_called()
            self.assertEqual([path.suffix for path in self.cache.iterdir()], [".mp3"])

            self.window.stacked_widget.setCurrentWidget(view)
            view.play_current_tts()
            play_audio.assert_called_once()
            generate.assert_called_once()

    def test_batch_cancel_finishes_current_file_and_allows_navigation(self):
        started, release, run = self.gated_task({"success": True, "count": 1})
        calls = []
        imported_sets = [{"id": "first", "title": "First"}]

        def import_file(path, custom_title):
            calls.append((path, custom_title))
            return run()

        self.window.home_view.db = SimpleNamespace(import_from_csv=import_file, get_card_sets=lambda: imported_sets)
        self.window.handle_batch_import(["first.csv", "second.csv"])
        self.wait_for(started.is_set)
        self.window.show_settings()
        self.assertFalse(self.window.btn_logout.isEnabled())
        self.window.cancel_import_button.click()
        release.set()
        self.wait_for(lambda: self.window.import_worker is None)
        self.assertEqual(calls, [("first.csv", None)])
        self.assertEqual(self.window.my_sets_view.all_sets_data, imported_sets)
        self.assertIs(self.window.stacked_widget.currentWidget(), self.window.settings_view)
        self.assertTrue(self.window.btn_logout.isEnabled())
        message = self.window.findChild(QMessageBox)
        self.assertIn("Skipped 1", message.text())
        self.assertFalse(message.isModal())
        message.close()

    def test_closing_waits_for_single_csv_and_does_not_fetch_the_set_list(self):
        started, release, run = self.gated_task({"success": True, "count": 1})
        calls = []

        def import_file(path, custom_title):
            calls.append((path, custom_title))
            return run()

        def refresh_sets():
            calls.append("refresh")
            return []

        self.window.home_view.db = SimpleNamespace(import_from_csv=import_file, get_card_sets=refresh_sets)
        self.window.handle_import({"file_path": "word.csv", "title": "Custom name"})
        self.wait_for(started.is_set)
        self.assertFalse(self.window.close())
        self.assertTrue(self.window.isVisible())
        release.set()
        self.wait_for(lambda: not self.window.isVisible())
        self.assertEqual(calls, [("word.csv", "Custom name")])
        self.assertIsNone(self.window.findChild(QMessageBox))

    def test_closing_waits_for_search_and_speech_workers(self):
        search_started, release_search, run_search = self.gated_task([{"word": "late"}])
        speech_started, release_speech, run_speech = self.gated_task([b"audio"])
        sets = self.window.my_sets_view
        self.window.stacked_widget.setCurrentWidget(sets)
        sets.db = SimpleNamespace(search_words=lambda _: run_search())
        sets.search_mode.setCurrentIndex(1)
        sets.search_input.setText("late")
        sets.perform_search()
        self.wait_for(search_started.is_set)

        study = self.window.study_view
        study.load_cards([{"id": "a", "word": "apple", "definition": "fruit"}])
        self.window.stacked_widget.setCurrentWidget(study)
        fake_audio = SimpleNamespace(stream=lambda: iter(run_speech()))
        with patch("src.backend.tts.gTTS", return_value=fake_audio):
            study.play_current_tts()
            self.wait_for(speech_started.is_set)

            self.assertFalse(self.window.close())
            release_search.set()
            self.wait_for(lambda: sets.word_search_worker is None)
            self.assertTrue(self.window.isVisible())
            release_speech.set()
            self.wait_for(lambda: not self.window.isVisible())
            self.assertEqual(sets.word_results_layout.count(), 0)
            self.assertEqual(list(self.cache.iterdir()), [])
