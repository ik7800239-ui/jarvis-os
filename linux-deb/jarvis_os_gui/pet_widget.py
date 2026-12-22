"""Lightweight QPainter Animated Companion Pet & Floating Mini-Orb for PyQt5."""

from __future__ import annotations

import math
from typing import Any

from PyQt5.QtCore import QPoint, Qt, QTimer, pyqtSignal
from PyQt5.QtGui import QBrush, QColor, QLinearGradient, QPainter, QPen, QPolygon
from PyQt5.QtWidgets import QHBoxLayout, QLabel, QLineEdit, QPushButton, QVBoxLayout, QWidget


class AnimatedPetWidget(QWidget):
    """Renders Goku / Ultra Instinct / Jarvis Orb / Cyber Neko at ~15 FPS (<1% CPU)."""

    clicked = pyqtSignal()

    def __init__(self, pet_cfg: dict[str, Any] | None = None, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self._cfg = pet_cfg or {"id": "goku", "name": "Goku", "color": "#f97316", "aura": "#facc15", "hair": "spiky"}
        self._phase = 0.0
        self.setFixedSize(64, 64)
        self.setToolTip(f"{self._cfg.get('name', 'Pet')} — Tap to interact")
        self._timer = QTimer(self)
        self._timer.timeout.connect(self._tick)
        self._timer.start(150)

    def set_pet_config(self, cfg: dict[str, Any]) -> None:
        self._cfg = cfg
        self.setVisible(bool(cfg.get("enabled", True)) and cfg.get("id") != "none")
        self.setToolTip(f"{cfg.get('name', 'Pet')} — JarvisOS Companion")
        self.update()

    def _tick(self) -> None:
        if self.isVisible() and not self.isMinimized():
            self._phase += 0.25
            self.update()

    def mousePressEvent(self, event) -> None:  # noqa: N802
        self.clicked.emit()
        super().mousePressEvent(event)

    def paintEvent(self, event) -> None:  # noqa: N802
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing)
        w, h = self.width(), self.height()
        cx, cy = w // 2, h // 2 + int(math.sin(self._phase) * 2.5)
        main_col = QColor(self._cfg.get("color", "#f97316"))
        aura_col = QColor(self._cfg.get("aura", "#facc15"))
        hair_style = self._cfg.get("hair", "spiky")

        # Pulsing outer aura
        aura_col.setAlpha(int(65 + 45 * abs(math.sin(self._phase * 1.4))))
        p.setPen(QPen(aura_col, 2))
        p.setBrush(QBrush(aura_col))
        p.drawEllipse(cx - 24, cy - 24, 48, 48)

        # Character body/head silhouette
        if hair_style == "mist" or self._cfg.get("id") == "mist":
            p.setBrush(QBrush(QColor("#e2e8f0")))
            p.setPen(QPen(QColor("#94a3b8"), 1.2))
            p.drawEllipse(cx - 15, cy - 16, 30, 26)
            p.drawRect(cx - 15, cy - 4, 30, 16)
            p.setBrush(QBrush(QColor("#0f172a")))
            p.drawEllipse(cx - 7, cy - 5, 4, 5)
            p.drawEllipse(cx + 3, cy - 5, 4, 5)
            p.setBrush(QBrush(QColor("#f9a8d4")))
            p.setPen(Qt.NoPen)
            p.drawEllipse(cx - 10, cy + 1, 4, 3)
            p.drawEllipse(cx + 6, cy + 1, 4, 3)
        elif hair_style == "spiky":
            # Spiky Saiyan hair crown
            p.setBrush(QBrush(QColor("#111827") if self._cfg.get("id") == "goku" else main_col))
            p.setPen(QPen(aura_col, 1.4))
            spikes = QPolygon([
                QPoint(cx - 18, cy - 6),
                QPoint(cx - 22, cy - 18),
                QPoint(cx - 10, cy - 13),
                QPoint(cx - 4, cy - 26),
                QPoint(cx + 4, cy - 15),
                QPoint(cx + 16, cy - 23),
                QPoint(cx + 13, cy - 10),
                QPoint(cx + 22, cy - 8),
                QPoint(cx + 14, cy - 1),
            ])
            p.drawPolygon(spikes)
            # Gi torso / glowing core
            p.setBrush(QBrush(main_col))
            p.setPen(Qt.NoPen)
            p.drawEllipse(cx - 13, cy + 4, 26, 18)
            # Face
            p.setBrush(QBrush(QColor("#fde68a")))
            p.drawEllipse(cx - 11, cy - 11, 22, 19)
            p.setBrush(QBrush(QColor("#0f172a")))
            p.drawEllipse(cx - 5, cy - 3, 3, 4)
            p.drawEllipse(cx + 2, cy - 3, 3, 4)
        elif hair_style == "ears":
            p.setBrush(QBrush(main_col))
            p.setPen(QPen(aura_col, 1.5))
            p.drawPolygon(QPolygon([QPoint(cx - 14, cy - 8), QPoint(cx - 18, cy - 22), QPoint(cx - 4, cy - 13)]))
            p.drawPolygon(QPolygon([QPoint(cx + 4, cy - 13), QPoint(cx + 18, cy - 22), QPoint(cx + 14, cy - 8)]))
            p.drawEllipse(cx - 14, cy - 12, 28, 26)
            p.setBrush(QBrush(QColor("#ffffff")))
            p.drawEllipse(cx - 6, cy - 3, 4, 4)
            p.drawEllipse(cx + 2, cy - 3, 4, 4)
        else:
            grad = QLinearGradient(cx - 16, cy - 16, cx + 16, cy + 16)
            grad.setColorAt(0, QColor("#ffffff"))
            grad.setColorAt(0.4, aura_col)
            grad.setColorAt(1, main_col)
            p.setBrush(QBrush(grad))
            p.setPen(QPen(aura_col, 1.5))
            p.drawEllipse(cx - 16, cy - 16, 32, 32)


class FloatingMiniOrbWindow(QWidget):
    """Always-on-top compact Floating Window / Mini Orb for multitasking over other Linux apps."""

    restore_requested = pyqtSignal()
    quick_ask = pyqtSignal(str)

    def __init__(self, pet_cfg: dict[str, Any] | None = None) -> None:
        super().__init__(None, Qt.WindowStaysOnTopHint | Qt.Tool)
        self.setWindowTitle("JarvisOS Mini")
        self.setFixedWidth(320)
        self.setStyleSheet(
            "QWidget { background: #070d1d; color: #f8fafc; border-radius: 12px; }"
            "QLineEdit { background: #0f172a; border: 1px solid #22d3ee; padding: 6px; border-radius: 8px; color: #fff; }"
            "QPushButton { background: #06b6d4; color: #04101f; font-weight: bold; border-radius: 8px; padding: 6px 10px; }"
        )
        lay = QVBoxLayout(self)
        top = QHBoxLayout()
        self.pet = AnimatedPetWidget(pet_cfg, self)
        self.pet.setFixedSize(44, 44)
        self.status_lbl = QLabel("JarvisOS Mini • Ready")
        btn_full = QPushButton("Expand")
        btn_full.clicked.connect(self.restore_requested.emit)
        top.addWidget(self.pet)
        top.addWidget(self.status_lbl, 1)
        top.addWidget(btn_full)
        lay.addLayout(top)

        self.reply_lbl = QLabel("Kuch bhi poochein ya command bolein...")
        self.reply_lbl.setWordWrap(True)
        self.reply_lbl.setStyleSheet("color: #cbd5e1; padding: 4px; font-size: 12px;")
        lay.addWidget(self.reply_lbl)

        row = QHBoxLayout()
        self.inp = QLineEdit()
        self.inp.setPlaceholderText("Ask JarvisOS...")
        self.inp.returnPressed.connect(self._send)
        btn_go = QPushButton("Send")
        btn_go.clicked.connect(self._send)
        row.addWidget(self.inp, 1)
        row.addWidget(btn_go)
        lay.addLayout(row)

    def _send(self) -> None:
        txt = self.inp.text().strip()
        if not txt:
            return
        self.inp.clear()
        self.status_lbl.setText("Thinking...")
        self.quick_ask.emit(txt)
