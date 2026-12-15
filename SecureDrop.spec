# -*- mode: python ; coding: utf-8 -*-
# Сборка: build_exe.bat или python -m PyInstaller --noconfirm SecureDrop.spec

EXCLUDES = [
    'numpy', 'PIL', 'yaml', 'charset_normalizer', 'pandas', 'scipy', 'matplotlib', 'IPython',
    'pytest', 'setuptools', 'pip', 'wheel', 'pkg_resources', 'distutils',
    'unittest', 'pydoc', 'doctest', 'lib2to3', 'sqlite3', 'xmlrpc', 'ftplib', 'smtplib',
    'imaplib', 'poplib', 'telnetlib', 'curses', 'multiprocessing', 'asyncio', 'webbrowser',
]

a = Analysis(
    ['transit.py'],
    pathex=['.'],
    binaries=[],
    datas=[('assets/securedrop.ico', 'assets')],
    hiddenimports=['mlkem768', 'sd_clipboard', 'sd_crypto', 'sd_hotspot', 'sd_theme'],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=EXCLUDES,
    noarchive=False,
    optimize=0,
)
pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name='SecureDrop',
    icon='assets/securedrop.ico',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    runtime_tmpdir=None,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    version='version_info.txt',
)
