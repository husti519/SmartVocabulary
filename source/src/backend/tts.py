import hashlib
import os
from pathlib import Path

from gtts import gTTS
from PySide6.QtCore import QIODevice, QObject, QSaveFile, QThread, QUrl, Signal
from PySide6.QtMultimedia import QAudioOutput, QMediaDevices, QMediaPlayer

from ..utils.logger import log_exception, log_info
from ..utils.path_utils import get_external_path


class SpeechWorker(QThread):
    def __init__(self, text, lang, filename, parent=None):
        super().__init__(parent)
        self.text = text
        self.lang = lang
        self.filename = filename

    def run(self):
        try:
            audio = QSaveFile(os.fspath(self.filename))
            if not audio.open(QIODevice.WriteOnly):
                raise OSError(audio.errorString())
            parts = iter(gTTS(text=self.text, lang=self.lang, timeout=(3, 5)).stream())
            while not self.isInterruptionRequested():
                part = next(parts, None)
                if part is None:
                    break
                if audio.write(part) != len(part):
                    raise OSError(audio.errorString())
            if audio.pos() > 0 and not self.isInterruptionRequested() and not audio.commit():
                raise OSError(audio.errorString())
        except Exception as exc:
            log_exception("TTS", "Could not generate pronunciation audio", exc)


class TTSManager(QObject):
    idle = Signal()

    def __init__(self, parent=None):
        super().__init__(parent)
        self.tts_dir = Path(get_external_path("tts"))
        self.tts_dir.mkdir(parents=True, exist_ok=True)
        self.worker = None
        self.pending = None

        self.player = QMediaPlayer(self)
        self.audio_output = QAudioOutput(self)
        self.player.setAudioOutput(self.audio_output)
        self.audio_output.setVolume(1.0)

        self.devices = QMediaDevices(self)
        self.devices.audioOutputsChanged.connect(self.update_audio_device)

    def speak(self, text, lang="en"):
        if not text or not text.strip():
            return
        self.stop()
        cache_key = text if lang == "en" else f"{lang}:{text}"
        safe_text = hashlib.md5(cache_key.encode()).hexdigest()
        filename = self.tts_dir / f"tts_{safe_text}.mp3"
        if self.is_cached(filename):
            self.play_audio(filename)
            return
        self.pending = text, lang, filename
        self.start_pending()

    @staticmethod
    def is_cached(filename):
        try:
            return filename.stat().st_size > 0
        except OSError:
            return False

    def start_pending(self):
        if self.worker is not None or self.pending is None:
            return
        text, lang, filename = self.pending
        if self.is_cached(filename):
            self.pending = None
            self.play_audio(filename)
            return
        self.worker = SpeechWorker(text, lang, filename, self)
        self.worker.finished.connect(self.on_generated)
        self.worker.start()

    def on_generated(self):
        worker = self.worker
        self.worker = None
        worker.deleteLater()
        if self.pending is not None and self.pending[2] == worker.filename:
            self.pending = None
            if self.is_cached(worker.filename):
                self.play_audio(worker.filename)
        self.start_pending()
        if self.worker is None:
            self.idle.emit()

    def stop(self):
        self.pending = None
        self.player.stop()

    def stop_for_close(self):
        self.stop()
        if self.worker is not None:
            self.worker.requestInterruption()

    def play_audio(self, filename):
        self.player.setSource(QUrl.fromLocalFile(os.fspath(filename)))
        self.player.play()

    def update_audio_device(self):
        current_device = QMediaDevices.defaultAudioOutput()
        log_info("TTS", f"Audio device change detected: {current_device.description()}")
        self.audio_output.setDevice(current_device)
