from dataclasses import dataclass
from threading import Event
from time import monotonic
from uuid import uuid4

from PySide6.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout, QLabel, QMessageBox,
                             QPushButton, QFrame, QLineEdit, QScrollArea, QTextEdit, QSizePolicy,
                             QCheckBox, QDialog, QDialogButtonBox, QPlainTextEdit)
from PySide6.QtCore import Qt, Signal, QTimer, QThread, QPropertyAnimation, QEasingCurve, QEvent
from PySide6.QtGui import QKeySequence, QShortcut, QTextCursor
from ..backend.supabase_client import EditConflictError, SupabaseManager
from ..backend.crawler import GeminiWorker
from ..utils.logger import log_exception
from ..utils.set_edit_merge import MergeCancelled, merge_editor_draft
from .components.focus_button import FocusButton
from .components.loading_dialog import LoadingDialog

@dataclass
class SavedSetRefresh:
    started_at: float
    cards: list | None
    sets: list | None
    recent_sets: list | None


@dataclass
class LatestSetRead:
    snapshot: dict | None = None
    sets_snapshot: tuple | None = None
    error: str | None = None


class LatestSetWorker(QThread):
    def __init__(self, db, set_id, *, returning, parent=None):
        super().__init__(parent)
        self.db = db
        self.set_id = set_id
        self.returning = returning
        self.result = LatestSetRead()
        self.closing = Event()

    def run(self):
        if self.closing.is_set():
            return
        try:
            self.result.snapshot = self.db.get_card_set_for_edit(self.set_id)
        except LookupError:
            self.result.error = "This study set is no longer available."
        except Exception as exc:
            self.result.error = str(exc)
        if self.returning and not self.closing.is_set():
            started_at = monotonic()
            try:
                self.result.sets_snapshot = self.db.get_card_sets(), started_at
            except Exception as exc:
                log_exception("LatestSetWorker", "Could not refresh My Sets", exc)

    def stop_for_close(self):
        self.closing.set()


class SaveSetWorker(QThread):
    committed = Signal()

    def __init__(self, db, save_args, parent=None):
        super().__init__(parent)
        self.db = db
        self.save_args = save_args
        self.saved_set = None
        self.refresh = None
        self.conflict = False
        self.error = None
        self.closing = Event()

    def run(self):
        try:
            saved_set = self.db.save_card_set(**self.save_args)
            if not isinstance(saved_set, dict) or not saved_set.get("id"):
                raise ValueError("Supabase did not return the saved study set.")
        except EditConflictError:
            self.conflict = True
            return
        except Exception as e:
            self.error = str(e)
            return

        self.saved_set = saved_set
        if self.closing.is_set():
            return
        self.committed.emit()
        self.refresh = SavedSetRefresh(
            started_at=monotonic(),
            cards=self.read_after_save(lambda: self.db.get_cards(saved_set["id"]), "load saved cards"),
            sets=self.read_after_save(self.db.get_card_sets, "refresh My Sets"),
            recent_sets=self.read_after_save(lambda: self.db.get_recent_card_sets(limit=10), "refresh recent sets"),
        )

    def read_after_save(self, fetch, description):
        if self.closing.is_set():
            return None
        try:
            return fetch()
        except Exception as exc:
            log_exception("SaveSetWorker", f"Could not {description} after saving", exc)
            return None

    def stop_for_close(self):
        self.closing.set()

# CardInputRow에서 사용하는 텍스트 입력창. Tab 키 입력시 다음 컨트롤로 포커싱을 옮기기 위함.
class SmartTextEdit(QTextEdit):
    """Custom QTextEdit that emits signals for forward navigation and auto-expands."""
    tab_pressed = Signal()
    size_changed = Signal()

    def __init__(self, parent=None):
        super().__init__(parent)
        self.textChanged.connect(self.adjust_height)
        self.setVerticalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        self.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        self.setAcceptRichText(False)
        self.setFrameStyle(QFrame.NoFrame)
        self.adjust_height()

    def keyPressEvent(self, event):
        # Only handle forward Tab. Let system handle Shift+Tab or other keys.
        if event.key() == Qt.Key_Tab and not (event.modifiers() & Qt.ShiftModifier):
            self.tab_pressed.emit()
            event.accept()
            return 
        super().keyPressEvent(event)

    def adjust_height(self):
        self.document().setTextWidth(self.viewport().width())
        new_height = int(self.document().size().height()) + 15
        new_height = max(45, new_height)
        if self.height() != new_height:
            self.setFixedHeight(new_height)
            self.size_changed.emit()

# 카드셋 편집 화면의 단어 카드 위젯
class CardInputRow(QFrame):
    delete_requested = Signal(object)
    tab_reached_end = Signal(object)
    autofill_status_changed = Signal(bool)

    def __init__(self, card_id=None, parent=None, *, new_id=None):
        super().__init__(parent)
        self.card_id = card_id
        self.new_id = (new_id or str(uuid4())) if card_id is None else None
        self.setup_ui()

    def setup_ui(self):
        self.setMinimumHeight(170)
        self.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Minimum)
        self.setStyleSheet("""
            CardInputRow { background-color: white; border-bottom: 2px solid #E6E8EB; margin-bottom: 10px; }
            SmartTextEdit { border: none; border-bottom: 2px solid #2c3e50; background-color: transparent; padding: 5px 0px; font-size: 16px; color: #2c3e50; }
            SmartTextEdit:focus { border-bottom: 2px solid #3498db; }
            QLabel#header_label { font-size: 11px; font-weight: 800; color: #586380; letter-spacing: 1px; }
            QLabel#num_label { font-size: 18px; font-weight: 700; color: #2c3e50; }
            QMessageBox { background-color: #F7F8FA; }
            QMessageBox QPushButton {
                color: #2c3e50;
                background-color: #ffffff;
                border: 1px solid #ced4da;
                border-radius: 4px;
                padding: 5px 15px;
                min-height: 20px;
                min-width: 60px;
            }
            QMessageBox QPushButton:hover { background-color: #e9ecef; border-color: #adb5bd; }
        """)
        
        self.main_row_layout = QHBoxLayout(self)
        self.main_row_layout.setContentsMargins(10, 15, 10, 15)
        self.main_row_layout.setSpacing(30)
        self.main_row_layout.setAlignment(Qt.AlignTop)

        self.num_label = QLabel("1")
        self.num_label.setObjectName("num_label")
        self.num_label.setFixedWidth(30)
        self.num_label.setAlignment(Qt.AlignTop | Qt.AlignLeft)
        self.num_label.setContentsMargins(0, 5, 0, 0)
        self.main_row_layout.addWidget(self.num_label, 0, Qt.AlignTop)

        # TERM (Word)
        word_vbox = QVBoxLayout()
        word_vbox.setContentsMargins(0, 5, 0, 0)
        word_vbox.setSpacing(5)
        word_vbox.setAlignment(Qt.AlignCenter)
        word_hdr = QLabel("TERM")
        word_hdr.setObjectName("header_label")
        word_vbox.addWidget(word_hdr)
        word_vbox.addStretch()
        
        self.word_input = SmartTextEdit()
        self.word_input.setPlaceholderText("Enter term")
        word_vbox.addWidget(self.word_input)

        self.btn_autofill = FocusButton("✨ Auto-fill")
        self.btn_autofill.setCursor(Qt.PointingHandCursor)
        self.btn_autofill.setStyleSheet("""
            QPushButton { background-color: #f0f7ff; border: 1px solid #3498db; color: #3498db; border-radius: 4px; padding: 4px 8px; font-size: 11px; font-weight: bold; }
            QPushButton:hover { background-color: #3498db; color: white; }
            QPushButton:focus { border: 2px solid #2980b9; background-color: #e1f0ff; }
            QPushButton:disabled { background-color: #f5f5f5; border: 1px solid #ddd; color: #aaa; }
        """)
        word_vbox.addWidget(self.btn_autofill, 0, Qt.AlignLeft)
        self.main_row_layout.addLayout(word_vbox, 2)
        self.main_row_layout.setAlignment(word_vbox, Qt.AlignTop)

        # DEFINITION
        def_vbox = QVBoxLayout()
        def_vbox.setContentsMargins(0, 5, 0, 0)
        def_vbox.setSpacing(5)
        def_vbox.setAlignment(Qt.AlignTop)
        def_hdr = QLabel("DEFINITION")
        def_hdr.setObjectName("header_label")
        def_vbox.addWidget(def_hdr)
        def_vbox.addStretch()
        
        self.def_input = SmartTextEdit()
        self.def_input.setPlaceholderText("Enter definition")
        def_vbox.addWidget(self.def_input)
        self.main_row_layout.addLayout(def_vbox, 3)
        self.main_row_layout.setAlignment(def_vbox, Qt.AlignTop)

        # DELETE
        self.btn_delete = QPushButton("🗑️")
        self.btn_delete.setFixedSize(40, 40)
        self.btn_delete.setCursor(Qt.PointingHandCursor)
        self.btn_delete.setStyleSheet("QPushButton { background-color: transparent; color: #BDC3C7; border: none; font-size: 20px; } QPushButton:hover { color: #E74C3C; }")
        self.btn_delete.clicked.connect(lambda: self.delete_requested.emit(self))
        self.main_row_layout.addWidget(self.btn_delete, 0, Qt.AlignTop)

        # Wire Signals (Forward Only)
        self.word_input.tab_pressed.connect(lambda: self.btn_autofill.setFocus())
        self.word_input.size_changed.connect(self.update_row_height)
        
        self.btn_autofill.tab_pressed.connect(lambda: self.def_input.setFocus())
        self.btn_autofill.enter_pressed.connect(self.autofill_data)
        self.btn_autofill.clicked.connect(self.autofill_data)

        self.def_input.tab_pressed.connect(lambda: self.tab_reached_end.emit(self))
        self.def_input.size_changed.connect(self.update_row_height)

    def autofill_data(self):
        word = self.word_input.toPlainText().strip()
        if not word: return
        self.autofill_status_changed.emit(True)
        self.loading_dots = 0
        self.loading_timer = QTimer(self)
        self.loading_timer.timeout.connect(self.update_loading_animation)
        self.loading_timer.start(400)
        self.worker = GeminiWorker(word)
        self.worker.finished.connect(self.on_autofill_finished)
        self.worker.error.connect(self.on_autofill_error)
        self.worker.start()

    def update_loading_animation(self):
        self.loading_dots = (self.loading_dots + 1) % 4
        self.btn_autofill.setText(f"⌛ Fetching{'.' * self.loading_dots}")

    def on_autofill_finished(self, definition_text):
        self.stop_loading_animation()
        if definition_text:
            self.def_input.setPlainText(definition_text)
            self.def_input.setFocus()

    def on_autofill_error(self, err_msg):
        self.stop_loading_animation()
        QMessageBox.warning(self, "Auto-fill Error", f"Failed to fetch word data:\n{err_msg}")

    def stop_loading_animation(self):
        if hasattr(self, 'loading_timer'): self.loading_timer.stop()
        self.autofill_status_changed.emit(False)
        self.btn_autofill.setText("✨ Auto-fill")

    def update_row_height(self):
        max_child_h = max(self.word_input.height(), self.def_input.height())
        new_row_height = max(170, max_child_h + 80)
        if self.height() != new_row_height:
            self.setFixedHeight(new_row_height)
            self.updateGeometry()

    def get_draft(self):
        return {
            "id": self.card_id,
            "new_id": self.new_id,
            "word": self.word_input.toPlainText(),
            "definition": self.def_input.toPlainText(),
        }

class CreateSetView(QWidget):
    cancel_requested = Signal()
    back_snapshot_ready = Signal(object)
    save_success = Signal(dict, object)
    request_idle = Signal()

    def __init__(self, parent=None):
        super().__init__(parent)
        self.db = SupabaseManager()
        self.rows = []
        self.edit_set_id = None
        self.edit_snapshot = None
        self.is_saving = False
        self.save_worker = None
        self.latest_set_worker = None
        self.has_conflict = False
        self.is_autofilling = False
        self.search_matches = []
        self.current_search_index = -1
        self.is_search_visible = False
        self.is_search_navigation_active = False
        self.current_search_field = None
        self.setup_ui()

    @property
    def is_busy(self):
        return self.is_saving or self.latest_set_worker is not None

    def stop_for_close(self):
        for worker in (self.save_worker, self.latest_set_worker):
            if worker is not None:
                worker.stop_for_close()

    def setup_ui(self):
        self.main_layout = QVBoxLayout(self)
        self.main_layout.setContentsMargins(100, 20, 100, 20)
        self.main_layout.setSpacing(15)

        # Header: Back Button (Repositioned and restyled)
        header_back_layout = QHBoxLayout()
        self.btn_cancel = QPushButton("← Back")
        self.btn_cancel.setStyleSheet("""
            QPushButton {
                background: none;
                border: none;
                color: #3498db;
                font-size: 15px;
                font-weight: 700;
            }
            QPushButton:hover { text-decoration: underline; }
        """)
        self.btn_cancel.setCursor(Qt.PointingHandCursor)
        self.btn_cancel.clicked.connect(self.on_cancel_requested)
        header_back_layout.addWidget(self.btn_cancel)
        header_back_layout.addStretch()
        self.main_layout.addLayout(header_back_layout)

        header_widget = QWidget()
        header_layout = QHBoxLayout(header_widget)
        self.title_main = QLabel("Create a new study set")
        self.title_main.setStyleSheet("font-size: 24px; font-weight: 800; color: #2c3e50;")
        header_layout.addWidget(self.title_main)
        header_layout.addStretch()

        self.btn_save = QPushButton("Save")
        self.btn_save.setMinimumWidth(120)
        self.btn_save.setFixedHeight(50)
        self.btn_save.setStyleSheet("""
            QPushButton { background-color: #3498db; color: white; border-radius: 8px; padding: 0 16px; font-size: 16px; font-weight: 800; }
            QPushButton:hover { background-color: #2980b9; }
            QPushButton:disabled { background-color: #e6e8eb; color: #586380; }
        """)
        self.btn_save.clicked.connect(self.save_set)
        header_layout.addWidget(self.btn_save)
        self.main_layout.addWidget(header_widget)

        self.conflict_banner = QLabel()
        self.conflict_banner.setWordWrap(True)
        self.conflict_banner.setStyleSheet("QLabel { background: #fff0d4; color: #633900; padding: 10px; border-radius: 6px; }")
        self.main_layout.addWidget(self.conflict_banner)
        self.conflict_banner.hide()

        info_layout = QVBoxLayout()
        self.title_input = QLineEdit()
        self.title_input.setPlaceholderText('Enter a title...')
        self.title_input.setStyleSheet("QLineEdit { border: none; border-bottom: 2px solid #2c3e50; background-color: transparent; padding: 8px 0px; font-size: 18px; font-weight: 700; color: #2c3e50; }")
        info_layout.addWidget(self.title_input)
        self.desc_input = QLineEdit()
        self.desc_input.setPlaceholderText("Add a description...")
        self.desc_input.setStyleSheet("QLineEdit { border: none; border-bottom: 2px solid #E6E8EB; background-color: transparent; padding: 8px 0px; font-size: 15px; color: #586380; }")
        info_layout.addWidget(self.desc_input)
        self.setup_search_bar(info_layout)
        self.main_layout.addLayout(info_layout)

        self.scroll_area = QScrollArea()
        self.scroll_area.setWidgetResizable(True)
        self.scroll_area.setStyleSheet("border: none; background: transparent;")
        self.scroll_content = QWidget()
        self.rows_layout = QVBoxLayout(self.scroll_content)
        self.rows_layout.setAlignment(Qt.AlignTop)
        self.scroll_area.setWidget(self.scroll_content)
        self.main_layout.addWidget(self.scroll_area)

        buttons_layout = QHBoxLayout()
        self.btn_add_card = QPushButton("+ ADD CARD")
        self.btn_add_card.setFixedSize(140, 50)
        self.btn_add_card.setStyleSheet("""
           QPushButton { 
                background-color: white;
                border: 2px solid #3498db;
                color: #3498db;
                border-radius: 8px;
                font-weight: 800;
                font-size: 13px;
            }
            QPushButton:hover { background-color: #3498db; color: white; }
        """)
        self.btn_add_card.clicked.connect(self.add_and_scroll)
        buttons_layout.addWidget(self.btn_add_card)
        buttons_layout.addStretch()
        self.main_layout.addLayout(buttons_layout)

        for _ in range(3): self.add_row()
        self.setup_shortcuts()

    def setup_shortcuts(self):
        self.search_shortcut = QShortcut(QKeySequence.Find, self)
        self.search_shortcut.setContext(Qt.WidgetWithChildrenShortcut)
        self.search_shortcut.activated.connect(self.show_search_bar)

        self.close_search_shortcut = QShortcut(QKeySequence(Qt.Key_Escape), self)
        self.close_search_shortcut.setContext(Qt.WidgetWithChildrenShortcut)
        self.close_search_shortcut.activated.connect(self.hide_search_bar)
        self.close_search_shortcut.setEnabled(False)

    def setup_search_bar(self, parent_layout):
        self.search_bar = QFrame()
        self.search_bar.setObjectName("CreateSetSearchBar")
        self.search_bar.setMaximumHeight(0)
        self.search_bar.hide()
        self.search_bar.setStyleSheet("""
            QFrame#CreateSetSearchBar {
                background-color: white;
                border: 1px solid #E6E8EB;
                border-radius: 8px;
            }
            QLineEdit {
                padding: 8px 10px;
                border: 1px solid #ced4da;
                border-radius: 6px;
                background-color: white;
                color: #2c3e50;
                font-size: 14px;
            }
            QPushButton {
                background-color: white;
                border: 1px solid #ced4da;
                border-radius: 6px;
                color: #2c3e50;
                font-weight: bold;
                padding: 7px 10px;
            }
            QPushButton:hover {
                border-color: #3498db;
                color: #3498db;
            }
            QCheckBox {
                color: #586380;
                background: transparent;
                border: none;
                font-size: 13px;
                font-weight: 600;
                spacing: 5px;
            }
        """)

        search_layout = QHBoxLayout(self.search_bar)
        search_layout.setContentsMargins(12, 8, 12, 8)
        search_layout.setSpacing(8)

        self.search_input = QLineEdit()
        self.search_input.setPlaceholderText("Search terms and definitions...")
        self.search_input.textChanged.connect(self.update_search_matches)
        self.search_input.returnPressed.connect(self.goto_next_search_match)
        search_layout.addWidget(self.search_input, 1)

        self.chk_whole_word = QCheckBox("Whole word")
        self.chk_whole_word.toggled.connect(lambda: self.update_search_matches(self.search_input.text()))
        search_layout.addWidget(self.chk_whole_word)

        self.chk_case_sensitive = QCheckBox("Case sensitive")
        self.chk_case_sensitive.toggled.connect(lambda: self.update_search_matches(self.search_input.text()))
        search_layout.addWidget(self.chk_case_sensitive)

        self.search_count_label = QLabel("0 / 0")
        self.search_count_label.setMinimumWidth(55)
        self.search_count_label.setAlignment(Qt.AlignCenter)
        self.search_count_label.setStyleSheet("color: #586380; background: transparent; border: none; font-size: 13px;")
        search_layout.addWidget(self.search_count_label)

        self.btn_prev_match = QPushButton("Prev")
        self.btn_prev_match.clicked.connect(self.goto_prev_search_match)
        search_layout.addWidget(self.btn_prev_match)

        self.btn_next_match = QPushButton("Next")
        self.btn_next_match.clicked.connect(self.goto_next_search_match)
        search_layout.addWidget(self.btn_next_match)

        self.btn_close_search = QPushButton("Close")
        self.btn_close_search.clicked.connect(self.hide_search_bar)
        search_layout.addWidget(self.btn_close_search)

        # Clicking anywhere in the search controls returns Enter to search navigation.
        for widget in (
            self.search_bar,
            self.search_input,
            self.chk_whole_word,
            self.chk_case_sensitive,
            self.search_count_label,
            self.btn_prev_match,
            self.btn_next_match,
            self.btn_close_search,
        ):
            widget.installEventFilter(self)

        parent_layout.addWidget(self.search_bar)

        self.search_bar_height = 58
        self.search_animation = QPropertyAnimation(self.search_bar, b"maximumHeight")
        self.search_animation.setDuration(180)
        self.search_animation.setEasingCurve(QEasingCurve.OutCubic)
        self.search_animation.finished.connect(self.on_search_animation_finished)

    def show_search_bar(self):
        self.is_search_visible = True
        self.is_search_navigation_active = True
        self.close_search_shortcut.setEnabled(True)
        self.search_bar.show()
        self.search_animation.stop()
        self.search_animation.setStartValue(self.search_bar.maximumHeight())
        self.search_animation.setEndValue(self.search_bar_height)
        self.search_animation.start()
        self.search_input.setFocus()
        self.search_input.selectAll()
        self.update_search_matches(self.search_input.text())

    def hide_search_bar(self):
        self.clear_search_selection()
        self.is_search_visible = False
        self.is_search_navigation_active = False
        self.close_search_shortcut.setEnabled(False)
        self.search_animation.stop()
        self.search_animation.setStartValue(self.search_bar.height())
        self.search_animation.setEndValue(0)
        self.search_animation.start()

    def reset_search_bar(self):
        self.clear_search_selection()
        self.search_animation.stop()
        self.is_search_visible = False
        self.is_search_navigation_active = False
        self.close_search_shortcut.setEnabled(False)
        self.search_matches = []
        self.current_search_index = -1
        self.search_input.clear()
        self.chk_whole_word.setChecked(False)
        self.chk_case_sensitive.setChecked(False)
        self.update_search_count_label()
        self.search_bar.setMaximumHeight(0)
        self.search_bar.hide()

    def on_search_animation_finished(self):
        if not self.is_search_visible and self.search_bar.maximumHeight() == 0:
            self.search_bar.hide()

    def update_search_matches(self, query):
        self.clear_search_selection()
        self.search_matches = []
        self.current_search_index = -1

        normalized_query = query.strip()
        if normalized_query:
            whole_word = self.chk_whole_word.isChecked()
            case_sensitive = self.chk_case_sensitive.isChecked()
            search_query = normalized_query if case_sensitive else normalized_query.lower()
            query_len = len(normalized_query)

            for row in self.rows:
                for field in (row.word_input, row.def_input):
                    text = field.toPlainText()
                    start = 0
                    search_text = text if case_sensitive else text.lower()
                    while True:
                        found_at = search_text.find(search_query, start)
                        if found_at == -1:
                            break
                        if not whole_word or self.is_whole_word_match(text, found_at, query_len):
                            self.search_matches.append((row, field, found_at, query_len))
                        start = found_at + query_len

        self.update_search_count_label()

    def is_whole_word_match(self, text, start, length):
        before = text[start - 1] if start > 0 else ""
        after_index = start + length
        after = text[after_index] if after_index < len(text) else ""
        return not self.is_word_char(before) and not self.is_word_char(after)

    def is_word_char(self, char):
        return bool(char) and (char.isalnum() or char == "_")

    def update_search_count_label(self):
        total = len(self.search_matches)
        current = self.current_search_index + 1 if total and self.current_search_index >= 0 else 0
        self.search_count_label.setText(f"{current} / {total}")
        has_matches = total > 0
        self.btn_prev_match.setEnabled(has_matches)
        self.btn_next_match.setEnabled(has_matches)

    def goto_next_search_match(self):
        if not self.search_matches:
            return
        if self.current_search_index == len(self.search_matches) - 1:
            QMessageBox.information(self, "Search", "Reached the last match. Continuing from the first result.")
        self.current_search_index = (self.current_search_index + 1) % len(self.search_matches)
        self.focus_current_search_match()

    def goto_prev_search_match(self):
        if not self.search_matches:
            return
        self.current_search_index = (self.current_search_index - 1) % len(self.search_matches)
        self.focus_current_search_match()

    def focus_current_search_match(self):
        if not self.search_matches or self.current_search_index < 0:
            self.update_search_count_label()
            return

        row, field, start, length = self.search_matches[self.current_search_index]
        cursor = field.textCursor()
        cursor.setPosition(start)
        cursor.setPosition(start + length, QTextCursor.KeepAnchor)
        field.setTextCursor(cursor)
        self.current_search_field = field
        field.setFocus()
        QTimer.singleShot(10, lambda: self.scroll_area.ensureWidgetVisible(row))
        self.update_search_count_label()

    def clear_search_selection(self):
        field = self.current_search_field
        if field is not None:
            cursor = field.textCursor()
            cursor.clearSelection()
            field.setTextCursor(cursor)
            self.current_search_field = None

    def add_and_scroll(self):
        new_row = self.add_row()
        QTimer.singleShot(10, lambda: self.scroll_area.ensureWidgetVisible(new_row))

    def add_row(self, card_id=None, *, new_id=None):
        row = CardInputRow(card_id=card_id, new_id=new_id)
        row.num_label.setText(str(len(self.rows) + 1))
        row.delete_requested.connect(self.remove_row)
        row.tab_reached_end.connect(self.handle_row_tab_out)
        row.autofill_status_changed.connect(self.handle_autofill_status)
        row.word_input.installEventFilter(self)
        row.def_input.installEventFilter(self)
        row.word_input.viewport().installEventFilter(self)
        row.def_input.viewport().installEventFilter(self)
        row.word_input.textChanged.connect(self.refresh_search_if_visible)
        row.def_input.textChanged.connect(self.refresh_search_if_visible)
        # Apply current autofill lock state to the new row
        row.btn_autofill.setEnabled(not self.is_autofilling)
        
        self.rows_layout.addWidget(row)
        self.rows.append(row)
        self.refresh_search_if_visible()
        return row

    def eventFilter(self, obj, event):
        text_edit = self.get_event_text_edit(obj)

        if self.is_search_visible and event.type() == QEvent.MouseButtonPress:
            if obj is self.search_bar or self.search_bar.isAncestorOf(obj):
                self.is_search_navigation_active = True
            elif text_edit is not None:
                self.is_search_navigation_active = False

        if (
            self.is_search_visible
            and self.is_search_navigation_active
            and event.type() == QEvent.KeyPress
            and event.key() in (Qt.Key_Return, Qt.Key_Enter)
            and text_edit is not None
        ):
            self.goto_next_search_match()
            event.accept()
            return True

        if (
            self.is_search_visible
            and self.is_search_navigation_active
            and event.type() == QEvent.KeyPress
            and text_edit is not None
        ):
            self.is_search_navigation_active = False

        return super().eventFilter(obj, event)

    def get_event_text_edit(self, obj):
        if isinstance(obj, SmartTextEdit):
            return obj

        parent = obj.parentWidget() if hasattr(obj, "parentWidget") else None
        if isinstance(parent, SmartTextEdit) and obj is parent.viewport():
            return parent

        return None

    def refresh_search_if_visible(self):
        if self.is_search_visible:
            self.update_search_matches(self.search_input.text())

    def handle_autofill_status(self, is_busy):
        self.is_autofilling = is_busy
        # Toggle all autofill buttons based on global state
        for row in self.rows:
            row.btn_autofill.setEnabled(not is_busy)

    def handle_row_tab_out(self, current_row):
        idx = self.rows.index(current_row)
        if idx == len(self.rows) - 1: 
            next_row = self.add_row()
        else: 
            next_row = self.rows[idx + 1]
        
        next_row.word_input.setFocus()
        # Ensure the newly focused row is visible in the scroll area
        QTimer.singleShot(10, lambda: self.scroll_area.ensureWidgetVisible(next_row))

    def remove_row(self, row_widget):
        if self.is_autofilling:
            QMessageBox.warning(self, "Removing Disabled", "Please wait for the current auto-fill task to complete before Removing.")
            return
    
        if len(self.rows) <= 1: return

        self.rows_layout.removeWidget(row_widget)
        self.rows.remove(row_widget)
        row_widget.deleteLater()
        for i, r in enumerate(self.rows): r.num_label.setText(str(i + 1))
        self.scroll_content.adjustSize()
        self.refresh_search_if_visible()

    def clear_all(self):
        self.edit_set_id = None
        self.edit_snapshot = None
        self.set_conflict(False)
        self.title_main.setText("Create a new study set")
        self.show_draft({"title": "", "description": ""}, [])

    def show_draft(self, fields, cards):
        self.reset_search_bar()
        self.title_input.setText(fields.get("title") or "")
        self.desc_input.setText(fields.get("description") or "")
        for row in self.rows:
            self.rows_layout.removeWidget(row)
            row.deleteLater()
        self.rows = []
        for card in cards:
            row = self.add_row(card_id=card.get("id"), new_id=card.get("new_id"))
            row.word_input.setPlainText(card.get("word") or "")
            row.def_input.setPlainText(card.get("definition") or "")
        if not self.rows:
            for _ in range(3):
                self.add_row()
        QTimer.singleShot(10, lambda: self.scroll_area.verticalScrollBar().setValue(0))

    def load_set_data(self, set_data):
        try:
            snapshot = self.db.get_card_set_for_edit(set_data["id"])
        except Exception as exc:
            QMessageBox.critical(self, "Open Set Error", str(exc))
            return False

        self.edit_set_id = snapshot["set"]["id"]
        self.edit_snapshot = snapshot
        self.set_conflict(False)
        self.title_main.setText("Edit study set")
        self.show_draft(snapshot["set"], snapshot["cards"])
        return True

    def set_conflict(self, has_conflict):
        self.has_conflict = has_conflict
        if has_conflict:
            self.conflict_banner.setText(
                "Another device saved this study set first. Your draft is still here."
            )
        self.conflict_banner.setVisible(has_conflict)
        self.btn_save.setText("Review latest version" if has_conflict else "Save")
        self.btn_save.setEnabled(not self.is_busy)

    def review_latest_version(self):
        if self.is_autofilling:
            QMessageBox.warning(self, "Auto-fill in Progress", "Wait for auto-fill to finish before reviewing.")
            return
        self.start_latest_set_read(returning=False)

    def start_latest_set_read(self, *, returning):
        if self.is_busy or self.edit_set_id is None:
            return
        self.latest_set_worker = LatestSetWorker(self.db, self.edit_set_id, returning=returning, parent=self)
        self.latest_set_worker.finished.connect(self.on_latest_set_finished)
        self.btn_save.setEnabled(False)
        self.loading_dialog = LoadingDialog("Loading latest study set", self, dismissible=False)
        self.loading_dialog.show()
        self.latest_set_worker.start()

    def on_latest_set_finished(self):
        worker = self.latest_set_worker
        self.latest_set_worker = None
        worker.deleteLater()
        self.finish_request()
        if not worker.closing.is_set():
            result = worker.result
            if worker.returning:
                self.back_snapshot_ready.emit(result)
            elif result.snapshot is None:
                QMessageBox.critical(
                    self, "Load Latest Version Error", result.error or "This study set is no longer available."
                )
            else:
                self.apply_latest_version(result.snapshot)
        self.request_idle.emit()

    def apply_latest_version(self, latest):
        try:
            draft = {
                "set": {"title": self.title_input.text(), "description": self.desc_input.text()},
                "cards": [row.get_draft() for row in self.rows],
            }
            merged = merge_editor_draft(self.edit_snapshot, draft, latest, self.choose_conflict_value)
        except MergeCancelled:
            return
        except Exception as exc:
            QMessageBox.critical(self, "Load Latest Version Error", str(exc))
            return

        self.edit_snapshot = latest
        self.show_draft(merged["set"], merged["cards"])
        self.set_conflict(False)
        self.conflict_banner.setText("Latest version merged. Review your draft, then click Save.")
        self.conflict_banner.show()

    def choose_conflict_value(self, label, draft, latest):
        dialog = QDialog(self)
        dialog.setWindowTitle("Review Conflicting Edit")
        dialog.resize(720, 360)
        layout = QVBoxLayout(dialog)
        heading = QLabel(label)
        heading.setTextFormat(Qt.PlainText)
        heading.setWordWrap(True)
        layout.addWidget(heading)

        values = QHBoxLayout()
        for caption, value in (("My draft", draft), ("Latest saved version", latest)):
            column = QVBoxLayout()
            column.addWidget(QLabel(caption))
            if value is None:
                text = "Card removed"
            elif isinstance(value, tuple):
                text = "\n\n".join(value)
            else:
                text = value
            preview = QPlainTextEdit(text)
            preview.setReadOnly(True)
            column.addWidget(preview)
            values.addLayout(column)
        layout.addLayout(values)

        buttons = QDialogButtonBox(QDialogButtonBox.Cancel)
        buttons.addButton("Use My Draft", QDialogButtonBox.ActionRole).clicked.connect(lambda: dialog.done(1))
        buttons.addButton("Use Latest", QDialogButtonBox.ActionRole).clicked.connect(lambda: dialog.done(2))
        buttons.rejected.connect(dialog.reject)
        layout.addWidget(buttons)
        choice = dialog.exec()
        if choice == QDialog.Rejected:
            raise MergeCancelled
        return draft if choice == 1 else latest

    def on_cancel_requested(self):
        if self.is_busy:
            return
        if self.is_autofilling:
            QMessageBox.warning(self, "Action Disabled", "Please wait for the current auto-fill task to complete.")
            return
        if self.has_conflict and QMessageBox.question(
            self,
            "Discard Unsaved Draft?",
            "Discard your unsaved draft and return to the study set?",
            QMessageBox.Discard | QMessageBox.Cancel,
            QMessageBox.Cancel,
        ) != QMessageBox.Discard:
            return
        self.cancel_requested.emit()

    def save_set(self):
        if self.is_busy:
            return
        if self.has_conflict:
            self.review_latest_version()
            return
        if self.is_autofilling:
            QMessageBox.warning(self, "Saving Disabled", "Please wait for the current auto-fill task to complete before Saving.")
            return

        title = self.title_input.text().strip()
        if not title:
            QMessageBox.warning(self, "Validation Error", "Please enter a title for this study set.")
            return
            
        original_cards = {card["id"]: card for card in self.edit_snapshot["cards"]} if self.edit_snapshot else {}
        cards_data = []
        for row in self.rows:
            card = row.get_draft()
            if card["id"] in original_cards:
                original = original_cards[card["id"]]
                for field in ("word", "definition"):
                    card[field] = original[field] if card[field] == (original[field] or "") else card[field].strip()
                cards_data.append(card)
            else:
                word, definition = card["word"].strip(), card["definition"].strip()
                if word and definition:
                    cards_data.append({"new_id": card["new_id"], "word": word, "definition": definition})
                elif word or definition:
                    QMessageBox.warning(self, "Incomplete Card", "Fill in both fields or remove the unfinished card.")
                    return
        if not cards_data:
            QMessageBox.warning(self, "Validation Error", "Please add at least one complete card (term and definition).")
            return

        retained_ids = {card.get("id") for card in cards_data}
        save_args = {
            "set_id": self.edit_set_id,
            "expected_version": self.edit_snapshot["set"]["edit_version"] if self.edit_snapshot else None,
            "title": title,
            "description": self.desc_input.text().strip(),
            "cards": cards_data,
            "deleted_ids": [card_id for card_id in original_cards if card_id not in retained_ids],
        }

        self.is_saving = True
        self.btn_save.setEnabled(False)
        self.loading_dialog = LoadingDialog("Saving study set", self, dismissible=False)
        self.loading_dialog.show()

        self.save_worker = SaveSetWorker(self.db, save_args, self)
        self.save_worker.committed.connect(self.on_save_committed)
        self.save_worker.finished.connect(self.on_save_worker_finished)
        self.save_worker.start()

    def on_save_committed(self):
        self.loading_dialog.label.setText("Saved. Loading study set…")

    def on_save_worker_finished(self):
        worker = self.save_worker
        self.save_worker = None
        worker.deleteLater()
        self.finish_request()
        if not worker.closing.is_set():
            if worker.conflict:
                self.set_conflict(True)
                self.btn_save.setFocus()
            elif worker.error is not None:
                log_exception("CreateSetView.save_set", "Could not confirm the save", Exception(worker.error))
                QMessageBox.critical(self, "Save Error", f"Could not confirm the save:\n{worker.error}")
            else:
                self.save_success.emit(worker.saved_set, worker.refresh)
        self.request_idle.emit()

    def finish_request(self):
        self.loading_dialog.accept()
        self.loading_dialog.deleteLater()
        self.is_saving = False
        self.btn_save.setEnabled(not self.is_busy)
