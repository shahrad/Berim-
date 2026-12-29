# Icon road: the connector push is text-only, so the Berim icon
# (same artwork as the Android launcher icon,
# app/icon/ic_launcher_master.png.b64) rides as base64 text
# under assets/icon/, decoded before publish with SHA-256
# verification, same founded road as the Vazirmatn fonts. The ICO
# carries PNG entries at 16, 20, 24, 32, 40, 48, 64, 128 and 256 so
# exe, setup, shortcuts, taskbar and tray each get a native size;
# the PNG is the 256 bird for the window icon and tray base.
import base64, hashlib, pathlib, sys
ROOT = pathlib.Path(__file__).resolve().parent.parent
PINS = {
    "Berim.ico": "d61c6bae364f7dfb6e8921f139b8c4c4a7d86b619c226aec71e1b868203fe03e",
    "Berim.png": "1b068f41ea5482e48191cc9ae2cc686a6512317c086ebc07f2f8a07c19aac03d",
    # Installer wizard artwork, same mark on the Obsidian
    # surface color. BMP, not PNG: PNG wizard images need
    # Inno 6.5.2; BMP reads on every compiler. Large is the
    # founded 164:314 aspect above both display eras, small
    # is Inno's own 147 square.
    "WizardImage.bmp": "7b25ffd9d4de4fafb364ed20c91ddff5faefbf3e9bad94c821a9884da7d02df8",
    "WizardSmallImage.bmp": "ba63d13cc9dab309170ed8021e1dd20bfbe9b734c5adbae3d27241277d908e7b",
}
def main():
    out = ROOT / "src/WayOut.App/Assets"
    out.mkdir(parents=True, exist_ok=True)
    for name, pin in PINS.items():
        data = base64.b64decode((ROOT / "assets/icon" / (name + ".b64")).read_text())
        digest = hashlib.sha256(data).hexdigest()
        if digest != pin:
            print(f"icon hash mismatch {name}: {digest}", file=sys.stderr); return 1
        tmp = out / (name + ".tmp"); tmp.write_bytes(data); tmp.replace(out / name)
    print("icon decoded and verified"); return 0
if __name__ == "__main__":
    raise SystemExit(main())
