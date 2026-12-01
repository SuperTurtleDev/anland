#!/usr/bin/env bash
# Shared build-only protocol data and native Debian libinput backport.
# Callers provide run/die, the APT source helper, and their locked sources.json.

# Reuse APT's configured spelling: .gpg may be a symlink to .pgp, but
# Signed-By values for the same repository must still match byte for byte.
# APT shares repository options between HTTP and HTTPS entries.
hyprland_debian_archive_keyring() {
    python3 - "$1" "${2:-/etc/apt}" <<'PY'
from pathlib import Path
import re, sys

suite, config = sys.argv[1], Path(sys.argv[2])
uris = {'http://deb.debian.org/debian', 'https://deb.debian.org/debian'}
keys = set()
def record(source_uris, suites, key):
    if suite in suites.split() and any(u.rstrip('/') in uris for u in source_uris.split()) and key.strip():
        keys.add(key.strip())

paths = [config / 'sources.list'] + sorted((config / 'sources.list.d').glob('*.list')) + sorted((config / 'sources.list.d').glob('*.sources'))
for path in paths:
    if not path.is_file() or path.name == 'anland-hyprland-sources.list':
        continue
    text = path.read_text()
    if path.suffix == '.sources':
        for stanza in re.split(r'\n\s*\n', text):
            fields, field = {}, None
            for line in stanza.splitlines():
                if not line.strip() or line.lstrip().startswith('#'):
                    continue
                if line[0].isspace() and field:
                    fields[field] += ' ' + line.strip()
                elif ':' in line:
                    field, value = line.split(':', 1)
                    field = field.lower()
                    fields[field] = value.strip()
            if fields.get('enabled', 'yes').lower() == 'no':
                continue
            if {'deb', 'deb-src'} & set(fields.get('types', '').split()):
                record(fields.get('uris', ''), fields.get('suites', ''), fields.get('signed-by', ''))
    else:
        for line in text.splitlines():
            match = re.match(r'^\s*deb(?:-src)?\s+(?:\[([^\]]*)\]\s+)?(\S+)\s+(\S+)', line)
            if match:
                options, source_uri, source_suite = match.groups()
                key = re.search(r'(?:^|\s)signed-by=([^\s]+)', options or '')
                record(source_uri, source_suite, key[1] if key else '')
if len(keys) > 1:
    raise SystemExit(f'Conflicting existing Debian Signed-By values for {suite}: {sorted(keys)}')
if keys:
    print(next(iter(keys)))
else:
    for suffix in ('pgp', 'gpg'):
        key = Path('/usr/share/keyrings/debian-archive-keyring.' + suffix)
        if key.is_file():
            print(key)
            break
    else:
        raise SystemExit('Install debian-archive-keyring before fetching Debian sources')
PY
}

hyprland_prepare_protocols() {
    local lock=$1 work=$2 prefix=$3 offline=$4 jobs=$5 name=${6:-wayland-protocols} record version url sha archive tree build identity
    record=$(python3 - "$lock" "$name" <<'PY'
import json,sys
p=json.load(open(sys.argv[1]))['build_dependencies'][sys.argv[2]]
print(p['version'],p['url'],p['sha256'],sep='\t')
PY
    ) || return 1
    IFS=$'\t' read -r version url sha <<< "$record"
    [[ $version && $url == https://* && $sha =~ ^[0-9a-f]{64}$ ]] || return 1
    archive="$work/downloads/$name-$version.tar.${url##*.}"
    mkdir -p "$work/downloads" "$work/dependencies" || return 1
    if [[ ! -f $archive ]]; then
        [[ $offline != 1 ]] || { printf 'Missing offline protocol archive: %s\n' "$archive" >&2; return 1; }
        curl -fL --retry 3 -o "$archive.part" "$url" || return 1
        printf '%s  %s\n' "$sha" "$archive.part" | sha256sum -c --status - || return 1
        mv -- "$archive.part" "$archive" || return 1
    fi
    printf '%s  %s\n' "$sha" "$archive" | sha256sum -c --status - || return 1
    identity=$(printf '%s\n%s\n' "$sha" "$prefix" | sha256sum | cut -d' ' -f1) || return 1
    tree="$work/dependencies/$name-${sha:0:16}"
    build="$work/dependencies/build-$name-${identity:0:16}"
    if [[ -d $tree ]]; then
        [[ -f $tree/.anland-source-identity && $(cat "$tree/.anland-source-identity") == "$sha" ]] || return 1
    else
        mkdir -p "$tree" && tar -xf "$archive" -C "$tree" --strip-components=1 || return 1
        printf '%s\n' "$sha" > "$tree/.anland-source-identity" || return 1
    fi
    case $name in
        wayland-protocols)
            local -a setup=()
            [[ ! -f $build/meson-private/coredata.dat ]] || setup+=(--reconfigure)
            meson setup "${setup[@]}" "$build" "$tree" --prefix="$prefix" --libdir=lib \
                --wrap-mode=nodownload -Dtests=false || return 1
            meson compile -C "$build" -j "$jobs" && meson install -C "$build" --no-rebuild || return 1
            ;;
        hyprland-protocols)
            cmake -S "$tree" -B "$build" -G Ninja -DCMAKE_INSTALL_PREFIX="$prefix" \
                -DCMAKE_INSTALL_LIBDIR=lib -DCMAKE_INSTALL_DATADIR=share \
                -DFETCHCONTENT_FULLY_DISCONNECTED=ON || return 1
            cmake --build "$build" --parallel "$jobs" && cmake --install "$build" || return 1
            ;;
        *) printf 'Unsupported protocol data: %s\n' "$name" >&2; return 1 ;;
    esac
    PKG_CONFIG_PATH="$prefix/share/pkgconfig:$prefix/lib/pkgconfig" \
        pkg-config --exact-version="$version" "$name" || return 1
    printf 'HYPRLAND_BUILD_DATA %s %s (%s)\n' "$name" "$version" "$prefix"
}

hyprland_prepare_deb_libinput() {
    local lock=$1 work=$2 sysroot=$3 artifacts=$4 offline=$5 jobs=$6 record requested suite result tree version out stamp changes rows sha size file package
    record=$(python3 - "$lock" <<'PY'
import json,sys
p=json.load(open(sys.argv[1]))['build_dependencies']['libinput']
print(p['version'],p['suite'],sep='\t')
PY
    ) || return 1
    IFS=$'\t' read -r requested suite <<< "$record"
    result=$(anland_prepare_latest_apt_source libinput "$work/dependencies/libinput" '' "$offline" \
        "$(sha256sum "$lock" | cut -d' ' -f1)" "$suite" "$requested") || return 1
    IFS=$'\t' read -r tree version <<< "$result"
    [[ $version == "$requested" ]] || return 1
    HYPRLAND_LIBINPUT_VERSION="$version+anland5"
    HYPRLAND_LIBINPUT_PACKAGE_DIR="$tree/debian/libinput10"
    if [[ $(dpkg-parsechangelog -l "$tree/debian/changelog" -S Version) == "$version" ]]; then
        { printf 'libinput (%s) UNRELEASED; urgency=medium\n\n  * Native dependency backport for Anland Hyprland.\n\n -- Anland <build@localhost>  Mon, 30 Nov 2026 00:00:00 +0000\n\n' "$HYPRLAND_LIBINPUT_VERSION"
          cat "$tree/debian/changelog"; } > "$tree/debian/changelog.new" || return 1
        mv "$tree/debian/changelog.new" "$tree/debian/changelog" || return 1
    fi
    [[ $(dpkg-parsechangelog -l "$tree/debian/changelog" -S Version) == "$HYPRLAND_LIBINPUT_VERSION" ]] || return 1
    if [[ ${ANLAND_WITH_DEPS:-0} == 1 ]]; then
        [[ $offline != 1 ]] || return 1
        $SUDO apt-get build-dep -y --no-install-recommends -Pnoudeb "$tree" || return 1
    fi
    out=$(dirname -- "$tree") || return 1
    stamp=$(mktemp "$out/.libinput-build.XXXXXX") || return 1
    (cd "$tree" && env -u PKG_CONFIG_PATH -u PKG_CONFIG_LIBDIR -u CMAKE_PREFIX_PATH \
        -u LD_LIBRARY_PATH -u DESTDIR DEB_BUILD_OPTIONS="nocheck nodwz noautodbgsym parallel=$jobs" \
        DEB_BUILD_PROFILES=noudeb dpkg-buildpackage -b -nc -uc -us -Pnoudeb) || return 1
    changes="$out/libinput_${HYPRLAND_LIBINPUT_VERSION#*:}_arm64.changes"
    [[ -s $changes && $changes -nt $stamp ]] || return 1
    rows=$(awk '/^Checksums-Sha256:/ {inside=1; next}
        inside && /^[^ ]/ {exit}
        inside && NF == 3 {printf "%s\t%s\t%s\n", $1, $2, $3}' "$changes") || return 1
    local -A found=()
    while IFS=$'\t' read -r sha size file; do
        case $file in libinput10_*.deb|libinput-bin_*.deb|libinput-dev_*.deb) ;; *) continue ;; esac
        [[ $file != */* && $sha =~ ^[0-9a-f]{64}$ && $size =~ ^[0-9]+$ ]] || return 1
        [[ -s $out/$file && $out/$file -nt $stamp && $(stat -c %s "$out/$file") == "$size" ]] || return 1
        printf '%s  %s\n' "$sha" "$out/$file" | sha256sum -c --status - || return 1
        package=$(dpkg-deb -f "$out/$file" Package) || return 1
        [[ $(dpkg-deb -f "$out/$file" Architecture) == arm64 &&
           $(dpkg-deb -f "$out/$file" Version) == "$HYPRLAND_LIBINPUT_VERSION" && -z ${found[$package]+set} ]] || return 1
        found[$package]=1
        dpkg-deb -x "$out/$file" "$sysroot" || return 1
        if [[ $package != libinput-dev ]]; then
            cp -p "$out/$file" "$artifacts/" || return 1
            packages+=("$file")
        fi
    done <<< "$rows"
    [[ ${#found[@]} == 3 ]] || return 1
    sed -i "s|^prefix=/usr$|prefix=$sysroot/usr|" "$sysroot/usr/lib/$ARCH/pkgconfig/libinput.pc" || return 1
    rm -f -- "$stamp" || return 1
    printf 'HYPRLAND_NATIVE_DEPENDENCY libinput %s (arm64)\n' "$HYPRLAND_LIBINPUT_VERSION"
}
