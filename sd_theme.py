"""
Neuro-Slider Design System tokens for the Secure Drop PC Desktop App.

Exact 3 signature themes (default: 'journey'):
  - journey («Странствие»): deep night-sky navy #0A111F, teal #21897C, gold #E2BE70
  - light   («Светлая»):    alabaster #F4F4F6, pure white surfaces, terracotta #D84A26
  - classic («Классическая»): obsidian #0C0C0F, charcoal surfaces, terracotta #D84A26
"""
from __future__ import annotations

import json
import os
from dataclasses import dataclass

PREFS_PATH = os.path.join(os.path.expanduser("~"), ".securedrop_pc_prefs.json")


@dataclass(frozen=True)
class ThemePalette:
    id: str
    title: str
    hint: str
    is_dark: bool
    swatches: tuple[str, str, str, str]
    bg: str
    deep: str
    surface: str
    panel: str
    raised: str
    border: str
    accent: str
    accent_hover: str
    accent_soft: str
    accent_bg: str
    text: str
    text_secondary: str
    text_muted: str
    text_hint: str
    gold: str
    ok: str
    ok_bg: str
    warn: str
    warn_bg: str
    err: str
    err_bg: str


THEMES: dict[str, ThemePalette] = {
    "journey": ThemePalette(
        id="journey",
        title="Странствие",
        hint="темно-синяя, с золотом",
        is_dark=True,
        swatches=("#0A111F", "#1B2942", "#21897C", "#E2BE70"),
        bg="#0A111F",
        deep="#080E1A",
        surface="#111B2E",
        panel="#162238",
        raised="#1B2942",
        border="#2C3E5E",
        accent="#21897C",
        accent_hover="#1B7267",
        accent_soft="#A8E6D9",
        accent_bg="#14323A",
        text="#EEF3F8",
        text_secondary="#CBD5E1",
        text_muted="#94A3B8",
        text_hint="#697992",
        gold="#E2BE70",
        ok="#34D399",
        ok_bg="#102C2E",
        warn="#FBBF24",
        warn_bg="#2B2316",
        err="#F87171",
        err_bg="#311926",
    ),
    "light": ThemePalette(
        id="light",
        title="Светлая",
        hint="простая светлая",
        is_dark=False,
        swatches=("#F4F4F6", "#D4D4DA", "#D84A26", "#18181B"),
        bg="#F4F4F6",
        deep="#ECECEF",
        surface="#FFFFFF",
        panel="#FFFFFF",
        raised="#EEEEF1",
        border="#D4D4DA",
        accent="#D84A26",
        accent_hover="#BF3E1E",
        accent_soft="#A03014",
        accent_bg="#FBECE8",
        text="#18181B",
        text_secondary="#3F3F46",
        text_muted="#52525B",
        text_hint="#71717A",
        gold="#D84A26",
        ok="#047857",
        ok_bg="#E6F5F0",
        warn="#92540C",
        warn_bg="#FEF3E2",
        err="#B91C1C",
        err_bg="#FDECEC",
    ),
    "classic": ThemePalette(
        id="classic",
        title="Классическая",
        hint="темная с терракотой",
        is_dark=True,
        swatches=("#0C0C0F", "#22222B", "#D84A26", "#F5F5F6"),
        bg="#0C0C0F",
        deep="#111116",
        surface="#16161B",
        panel="#1C1C23",
        raised="#22222B",
        border="#2E2E3D",
        accent="#D84A26",
        accent_hover="#BF3E1E",
        accent_soft="#FFB39F",
        accent_bg="#331B16",
        text="#F5F5F6",
        text_secondary="#D4D4D8",
        text_muted="#A1A1AA",
        text_hint="#71717A",
        gold="#D84A26",
        ok="#34D399",
        ok_bg="#122722",
        warn="#FBBF24",
        warn_bg="#2A2213",
        err="#F87171",
        err_bg="#30161B",
    ),
}

THEME_ORDER = ("journey", "light", "classic")


def load_saved_theme() -> str:
    try:
        with open(PREFS_PATH, "r", encoding="utf-8") as f:
            data = json.load(f)
        t = data.get("theme", "journey")
        return t if t in THEMES else "journey"
    except Exception:
        return "journey"


def save_theme(theme_id: str) -> None:
    if theme_id not in THEMES:
        return
    try:
        with open(PREFS_PATH, "w", encoding="utf-8") as f:
            json.dump({"theme": theme_id}, f)
    except Exception:
        pass
