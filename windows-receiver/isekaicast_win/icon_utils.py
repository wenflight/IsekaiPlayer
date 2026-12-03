from __future__ import annotations

from pathlib import Path
from typing import Any


def build_cast_pixmap(size: int = 128) -> Any:
    from PySide6.QtCore import QPointF, QRectF, Qt
    from PySide6.QtGui import QColor, QLinearGradient, QPainter, QPainterPath, QPen, QPixmap

    pixmap = QPixmap(size, size)
    pixmap.fill(Qt.GlobalColor.transparent)

    painter = QPainter(pixmap)
    painter.setRenderHint(QPainter.RenderHint.Antialiasing, True)

    pad = size * 0.06
    rect = QRectF(pad, pad, size - 2 * pad, size - 2 * pad)
    grad = QLinearGradient(rect.topLeft(), rect.bottomRight())
    grad.setColorAt(0.0, QColor("#6366f1"))
    grad.setColorAt(1.0, QColor("#06b6d4"))

    painter.setPen(Qt.PenStyle.NoPen)
    painter.setBrush(grad)
    radius = size * 0.22
    painter.drawRoundedRect(rect, radius, radius)

    # Outer screen frame
    pen = QPen(QColor("#ffffff"))
    pen.setWidthF(max(2.0, size * 0.065))
    pen.setCapStyle(Qt.PenCapStyle.RoundCap)
    pen.setJoinStyle(Qt.PenJoinStyle.RoundJoin)
    painter.setPen(pen)
    painter.setBrush(Qt.BrushStyle.NoBrush)

    screen = QRectF(size * 0.22, size * 0.26, size * 0.56, size * 0.42)
    painter.drawRoundedRect(screen, size * 0.06, size * 0.06)

    # Play triangle inside screen
    tri = QPainterPath()
    tri.moveTo(QPointF(size * 0.45, size * 0.38))
    tri.lineTo(QPointF(size * 0.60, size * 0.47))
    tri.lineTo(QPointF(size * 0.45, size * 0.56))
    tri.closeSubpath()
    painter.setPen(Qt.PenStyle.NoPen)
    painter.setBrush(QColor("#ffffff"))
    painter.drawPath(tri)

    # Bottom stand bar
    painter.setPen(pen)
    painter.drawLine(QPointF(size * 0.34, size * 0.78), QPointF(size * 0.66, size * 0.78))

    painter.end()
    return pixmap


def build_qt_icon() -> Any:
    from PySide6.QtGui import QIcon

    icon = QIcon()
    for sz in (16, 24, 32, 48, 64, 128, 256):
        icon.addPixmap(build_cast_pixmap(sz))
    return icon


def generate_ico_file(output_path: str | Path) -> Path:
    from PIL import Image, ImageDraw

    target = Path(output_path)
    target.parent.mkdir(parents=True, exist_ok=True)

    size = 256
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    # Gradient-like rounded background
    pad = 16
    draw.rounded_rectangle(
        [pad, pad, size - pad, size - pad],
        radius=54,
        fill=(99, 102, 241, 255),
    )
    draw.rounded_rectangle(
        [pad + 6, pad + 6, size - pad - 6, size - pad - 6],
        radius=48,
        outline=(6, 182, 212, 180),
        width=6,
    )

    # Inner TV frame
    draw.rounded_rectangle(
        [56, 66, 200, 174],
        radius=14,
        outline=(255, 255, 255, 255),
        width=14,
    )
    # Play triangle
    draw.polygon([(114, 96), (156, 120), (114, 144)], fill=(255, 255, 255, 255))
    # Stand
    draw.line([(88, 198), (168, 198)], fill=(255, 255, 255, 255), width=14)

    img.save(
        target,
        format="ICO",
        sizes=[(256, 256), (128, 128), (64, 64), (48, 48), (32, 32), (16, 16)],
    )
    return target
