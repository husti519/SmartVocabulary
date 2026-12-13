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

from src.backend.supabase_client import EditConflictError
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

    def open_editor(self, db):
        for view in (self.window.create_set_view, self.window.my_sets_view,
                     self.window.my_sets_view.detail_view, self.window.home_view):
            view.db = db
        self.window.handle_edit_set({"id": "set-1"})
        return self.window.create_set_view

    def test_save_refreshes_views_in_worker_and_shows_confirmation_while_waiting(self):
        saved = {"id": "set-1", "title": "Windows draft", "description": "", "edit_version": 5}
        cards = [{"id": "card-1", "word": "apple", "definition": "fruit"}]
        started, release, load_cards = self.gated_task(cards)
        calls = []

        def off_gui(operation, result):
            self.assertNotEqual(QThread.currentThread(), self.app.thread())
            calls.append(operation)
            return result

        db = SimpleNamespace(
            get_card_set_for_edit=lambda _: {"set": {**saved, "edit_version": 4}, "cards": cards},
            save_card_set=lambda **_: off_gui("save", saved),
            get_cards=lambda _: off_gui("cards", load_cards()),
            get_card_sets=lambda: off_gui("sets", [saved]),
            get_recent_card_sets=lambda limit: off_gui("recent", []),
            update_card_star=lambda *_: None,
        )
        editor = self.open_editor(db)
        editor.btn_save.click()
        self.wait_for(started.is_set)
        self.wait_for(lambda: editor.loading_dialog.label.text().startswith("Saved."))
        self.assertFalse(editor.btn_save.isEnabled())
        release.set()
        self.wait_for(lambda: editor.save_worker is None)
        self.assertIs(self.window.stacked_widget.currentWidget(), self.window.my_sets_view)
        self.assertEqual(self.window.my_sets_view.detail_view.all_cards_original, cards)
        self.assertEqual(self.window.my_sets_view.all_sets_data, [saved])
        self.assertEqual(calls, ["save", "cards", "sets", "recent"])

    def test_save_conflict_turns_save_into_an_action_that_merges_the_latest_cards(self):
        saved = {"id": "set-1", "title": "Original", "description": "", "edit_version": 4}
        cards = [{"id": "card-1", "word": "apple", "definition": "fruit"}]
        remote_card = {"id": "card-2", "word": "pear", "definition": "added from Android"}
        latest = {"set": {**saved, "description": "Mobile draft", "edit_version": 5}, "cards": cards + [remote_card]}
        started, release, load_latest = self.gated_task(latest)
        reads = []
        saves = []

        def read_snapshot(set_id):
            reads.append(set_id)
            if len(reads) == 1:
                return {"set": saved, "cards": cards}
            return load_latest()

        def save(**kwargs):
            saves.append(kwargs)
            if len(saves) == 1:
                self.assertEqual(kwargs["expected_version"], 4)
                raise EditConflictError("Already saved elsewhere")
            return {**latest["set"], "title": kwargs["title"]}

        editor = self.open_editor(SimpleNamespace(
            get_card_set_for_edit=read_snapshot,
            save_card_set=save,
            get_cards=lambda _: latest["cards"],
            get_card_sets=lambda: [latest["set"]],
            get_recent_card_sets=lambda limit: [],
            update_card_star=lambda *_: None,
        ))
        editor.title_input.setText("Windows draft")
        editor.btn_save.click()
        self.wait_for(lambda: editor.save_worker is None)
        self.assertTrue(editor.conflict_banner.isVisible())
        self.assertTrue(editor.btn_save.isEnabled())
        self.assertEqual(editor.btn_save.text(), "Review latest version")
        self.assertEqual(editor.title_input.text(), "Windows draft")
        self.assertEqual(reads, ["set-1"])

        editor.btn_save.click()
        self.wait_for(started.is_set)
        self.assertFalse(editor.btn_save.isEnabled())
        self.assertEqual(len(saves), 1)
        release.set()
        self.wait_for(lambda: editor.latest_set_worker is None)
        self.assertEqual(editor.btn_save.text(), "Save")
        self.assertTrue(editor.btn_save.isEnabled())
        self.assertEqual(editor.title_input.text(), "Windows draft")
        self.assertEqual(editor.desc_input.text(), "Mobile draft")
        self.assertEqual([row.word_input.toPlainText() for row in editor.rows], ["apple", "pear"])
        self.assertEqual(editor.edit_snapshot["set"]["edit_version"], 5)
        editor.btn_save.click()
        self.wait_for(lambda: editor.save_worker is None)
        self.assertEqual(saves[-1]["expected_version"], 5)
        self.assertEqual([card["id"] for card in saves[-1]["cards"]], ["card-1", "card-2"])
        self.assertEqual(saves[-1]["deleted_ids"], [])

    def test_back_from_a_conflicting_edit_reloads_the_visible_detail(self):
        saved = {"id": "set-1", "title": "Original", "description": "", "edit_version": 4}
        cards = [{"id": "card-1", "word": "apple", "definition": "fruit"}]
        remote_card = {"id": "card-2", "word": "pear", "definition": "added from Android"}
        newest_set = {**saved, "title": "Renamed from mobile", "edit_version": 5}
        latest = {"set": newest_set, "cards": cards + [remote_card]}
        started, release, load_latest = self.gated_task(latest)
        reads = []

        def read_snapshot(set_id):
            reads.append(set_id)
            if len(reads) == 1:
                return {"set": saved, "cards": cards}
            return load_latest()

        def save(**_):
            raise EditConflictError("Already saved elsewhere")

        def list_sets():
            self.assertNotEqual(QThread.currentThread(), self.app.thread())
            return [newest_set]

        db = SimpleNamespace(
            get_card_set_for_edit=read_snapshot,
            save_card_set=save,
            get_card_sets=list_sets,
            update_card_star=lambda *_: None,
        )
        my_sets = self.window.my_sets_view
        my_sets.detail_view.db = db
        my_sets.open_detail(saved, cards=cards)
        self.window.stacked_widget.setCurrentWidget(my_sets)
        editor = self.open_editor(db)
        editor.btn_save.click()
        self.wait_for(lambda: editor.save_worker is None)
        self.assertTrue(editor.has_conflict)
        with patch.object(QMessageBox, "question", return_value=QMessageBox.Cancel):
            editor.btn_cancel.click()
        self.assertIs(self.window.stacked_widget.currentWidget(), editor)
        self.assertEqual(reads, ["set-1"])

        with patch.object(QMessageBox, "question", return_value=QMessageBox.Discard):
            editor.btn_cancel.click()
        self.wait_for(started.is_set)
        release.set()
        self.wait_for(lambda: self.window.stacked_widget.currentWidget() is my_sets)
        self.assertEqual(my_sets.detail_view.all_cards_original, cards + [remote_card])
        self.assertEqual(my_sets.detail_view.title_label.text(), "Renamed from mobile")
        self.assertEqual(my_sets.all_sets_data, [newest_set])

    def test_refresh_error_reports_that_the_study_set_was_saved(self):
        saved = {"id": "set-1", "title": "Words", "description": "", "edit_version": 4}
        cards = [{"id": "card-1", "word": "apple", "definition": "fruit"}]

        def load_cards(_):
            raise TimeoutError("slow connection")

        editor = self.open_editor(SimpleNamespace(
            get_card_set_for_edit=lambda _: {"set": saved, "cards": cards},
            save_card_set=lambda **_: saved,
            get_cards=load_cards,
            get_card_sets=lambda: [saved],
            get_recent_card_sets=lambda limit: [],
        ))
        with (patch.object(QMessageBox, "warning") as warning,
              patch("src.ui.create_set_view.log_exception")):
            editor.btn_save.click()
            self.wait_for(lambda: editor.save_worker is None)
        self.assertIs(self.window.stacked_widget.currentWidget(), self.window.my_sets_view)
        self.assertEqual(self.window.my_sets_view.all_sets_data, [saved])
        self.assertEqual(warning.call_args.args[1], "Study Set Saved")

    def test_closing_waits_for_the_save_and_skips_refresh(self):
        saved = {"id": "set-1", "title": "Words", "description": "", "edit_version": 4}
        cards = [{"id": "card-1", "word": "apple", "definition": "fruit"}]
        started, release, save = self.gated_task(saved)
        calls = []

        def refresh(*args, **kwargs):
            calls.append("refresh")
            return []

        editor = self.open_editor(SimpleNamespace(
            get_card_set_for_edit=lambda _: {"set": saved, "cards": cards},
            save_card_set=lambda **_: save(),
            get_cards=refresh,
            get_card_sets=refresh,
            get_recent_card_sets=refresh,
        ))
        editor.btn_save.click()
        self.wait_for(started.is_set)
        self.assertFalse(self.window.close())
        release.set()
        self.wait_for(lambda: not self.window.isVisible())
        self.assertEqual(calls, [])

    def test_search_ignores_old_results_and_skips_replaced_queries(self):
        view = self.window.my_sets_view
        self.window.stacked_widget.setCurrentWidget(view)
        started, release, run = self.gated_task([{"word": "old"}])
        calls = []

        def search(query):
            calls.append(query)
            return run() if query == "old" else [{"word": query}]

        view.db = SimpleNamespace(search_words=search)
        self.assertEqual(view.search_mode.currentText(), "Search Words")
        self.assertEqual(view.search_input.placeholderText(), "Search for specific words...")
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

        view.search_mode.setCurrentIndex(0)
        self.assertEqual(view.search_mode.currentText(), "Search Sets")
        view.btn_clear_search.click()
        self.assertEqual(view.search_mode.currentText(), "Search Words")
        self.assertEqual(view.search_input.text(), "")
        self.assertIs(view.content_stack.currentWidget(), view.grid_scroll)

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
