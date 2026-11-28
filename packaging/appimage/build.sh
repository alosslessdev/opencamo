#!/bin/sh
# Build an AppImage of the desktop client.
#
#   packaging/appimage/build.sh [--no-build]
#
# Output: dist/opencamo-desktop-x86_64.AppImage
# The AppImage bundles the binary and desktop entry; system libraries (glibc,
# Wayland/X11, OpenGL) are taken from the host, which is what AppImage expects.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
arch=x86_64
dist="$root/dist"
appdir="$dist/opencamo.AppDir"
tool="$dist/appimagetool-$arch.AppImage"

if [ "${1:-}" != "--no-build" ]; then
    ( cd "$root/desktop" && cargo build --release )
fi

rm -rf "$appdir"
install -Dm755 "$root/desktop/target/release/opencamo-desktop" "$appdir/usr/bin/opencamo-desktop"
install -Dm644 "$here/opencamo.desktop" "$appdir/usr/share/applications/opencamo.desktop"
install -Dm644 "$here/opencamo.desktop" "$appdir/opencamo.desktop"
install -Dm644 "$here/opencamo.png" "$appdir/usr/share/icons/hicolor/256x256/apps/opencamo.png"
install -Dm644 "$here/opencamo.png" "$appdir/opencamo.png"
ln -sf opencamo.png "$appdir/.DirIcon"

cat > "$appdir/AppRun" <<'INNER'
#!/bin/sh
exec "$APPDIR/usr/bin/opencamo-desktop" "$@"
INNER
chmod +x "$appdir/AppRun"

mkdir -p "$dist"
if [ ! -x "$tool" ]; then
    echo "downloading appimagetool"
    curl -fsSL -o "$tool" \
        "https://github.com/AppImage/appimagetool/releases/download/continuous/appimagetool-$arch.AppImage"
    chmod +x "$tool"
fi

ARCH=$arch "$tool" --appimage-extract-and-run "$appdir" "$dist/opencamo-desktop-$arch.AppImage"
echo "built $dist/opencamo-desktop-$arch.AppImage"
