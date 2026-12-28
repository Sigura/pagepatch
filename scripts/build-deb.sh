#!/usr/bin/env bash
set -euo pipefail

# =============================================================================
# build-deb.sh — Debian package build script for a Compose Multiplatform desktop app
#
# Builds the project's desktop module with its own Java runtime into a
# self-contained .deb and puts it in ./release. The same file works in every
# Gradle project: put it in the project root or in scripts/.
#
# The desktop module (default: desktop/) must apply the org.jetbrains.compose
# plugin and declare:
#   compose.desktop { application { nativeDistributions {
#       targetFormats(TargetFormat.Deb); packageName = "..."; packageVersion = "..." } } }
#
# Usage:
#   ./build-deb.sh [OPTIONS]
#
# Options:
#   --variant <type>    Build variant: debug (default) or release (ProGuard)
#   --module <dir>      Gradle module of the desktop app (default: desktop)
#   --clean             Run the module's clean task before building
#   --refresh-deps      Download dependencies again (after a download failed and
#                       Gradle remembers the file as missing)
#   --smoke-test        Unpack the .deb and start the app for a few seconds
#                       (uses xvfb-run when there is no display)
#   --install           Install the .deb with apt after a successful build
#   --no-color          Disable colored output (for CI)
#   --ci                CI mode: --no-color and no sudo prompt for --install
#   --help, -h          Show this help message
#
# Prerequisite auto-detection & repair:
#   • Linux with dpkg  — jpackage can't build a .deb on another system
#   • JDK 17+          — needs javac, jlink and jpackage; probes JAVA_HOME, PATH,
#                        /usr/lib/jvm, SDKMAN and ~/.jdks, and exports JAVA_HOME
#   • fakeroot, dpkg-deb, objcopy — used by jpackage and jlink
#   • Gradle wrapper   — permissions auto-fixed if gradlew is not executable
#
#   When prerequisites are missing, the script prints the apt command that
#   installs them and exits with a clear error message.
#
# The package is built for this machine's architecture and depends on this
# distribution's library package names: build on the oldest release you support.
#
# Examples:
#   ./build-deb.sh                                   # debug package
#   ./build-deb.sh --variant release --smoke-test    # release package, started once
#   ./build-deb.sh --clean --install                 # rebuild and install
#   ./build-deb.sh --ci --variant release            # CI pipeline
# =============================================================================

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# The project root is the nearest folder with the Gradle wrapper: the script may live in scripts/.
PROJECT_DIR="$SCRIPT_DIR"
while [[ ! -f "$PROJECT_DIR/gradlew" && "$PROJECT_DIR" != "/" ]]; do
    PROJECT_DIR="$(dirname "$PROJECT_DIR")"
done
if [[ ! -f "$PROJECT_DIR/gradlew" ]]; then
    echo "No Gradle wrapper (gradlew) found in ${SCRIPT_DIR} or above it."
    echo "Put this script in the project root or in a folder inside the project."
    exit 1
fi
cd "$PROJECT_DIR"
PROJECT_NAME=""
for settings in settings.gradle.kts settings.gradle; do
    [[ -f "$settings" ]] || continue
    PROJECT_NAME="$(sed -n 's/^rootProject\.name *= *["'"'"']\(.*\)["'"'"'].*/\1/p' "$settings" | head -1)"
    break
done
PROJECT_NAME="${PROJECT_NAME:-$(basename "$PROJECT_DIR")}"

# ── Defaults ────────────────────────────────────────────────────────────────
VARIANT="debug"
MODULE="desktop"
DO_CLEAN=false
DO_REFRESH=false
DO_SMOKE=false
DO_INSTALL=false
USE_COLOR=true
CI_MODE=false
SHOW_HELP=false
REQUIRED_JAVA=17
SMOKE_SECONDS=10

# ── Parse arguments ─────────────────────────────────────────────────────────
need_value() {
    if [[ $# -lt 2 || "$2" == --* ]]; then
        echo "Option $1 needs a value."
        echo "Run '$0 --help' for usage."
        exit 1
    fi
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --variant)
            need_value "$@"
            VARIANT="$2"
            shift 2
            ;;
        --module)
            need_value "$@"
            MODULE="${2%/}"
            shift 2
            ;;
        --clean)
            DO_CLEAN=true
            shift
            ;;
        --refresh-deps)
            DO_REFRESH=true
            shift
            ;;
        --smoke-test)
            DO_SMOKE=true
            shift
            ;;
        --install)
            DO_INSTALL=true
            shift
            ;;
        --no-color)
            USE_COLOR=false
            shift
            ;;
        --ci)
            CI_MODE=true
            USE_COLOR=false
            shift
            ;;
        --help|-h)
            SHOW_HELP=true
            shift
            ;;
        *)
            echo "Unknown option: $1"
            echo "Run '$0 --help' for usage."
            exit 1
            ;;
    esac
done

# ── Help ─────────────────────────────────────────────────────────────────────
if $SHOW_HELP; then
    awk '/^# =+$/ { n++; next } n == 1 { sub(/^# ?/, ""); print }' "$0"
    exit 0
fi

# ── Color helpers ───────────────────────────────────────────────────────────
if $USE_COLOR; then
    RED='\033[0;31m'
    GREEN='\033[0;32m'
    YELLOW='\033[1;33m'
    BLUE='\033[0;34m'
    BOLD='\033[1m'
    NC='\033[0m'
else
    RED=''; GREEN=''; YELLOW=''; BLUE=''; BOLD=''; NC=''
fi

# ── Logging helpers ─────────────────────────────────────────────────────────
info()    { echo -e "${GREEN}[info]${NC}  $*"; }
warn()    { echo -e "${YELLOW}[warn]${NC}  $*"; }
error()   { echo -e "${RED}[ERROR]${NC} $*"; }
header()  { echo -e "\n${BLUE}${BOLD}═══ $* ═══${NC}\n"; }
success() { echo -e "\n${GREEN}${BOLD}✓ $*${NC}\n"; }
fix()     { echo -e "  ${BLUE}💡 Fix:${NC} $*"; }

# Usage: fail_check "description" "fix instruction"
fail_check() {
    MISSING+=("$1")
    FIXES+=("$2")
}

# ── Validate variant ────────────────────────────────────────────────────────
VARIANT="$(echo "$VARIANT" | tr '[:upper:]' '[:lower:]')"
if [[ "$VARIANT" != "debug" && "$VARIANT" != "release" ]]; then
    error "Invalid variant: '$VARIANT'. Must be 'debug' or 'release'."
    exit 1
fi

# ── Banner ──────────────────────────────────────────────────────────────────
header "Debian Package Builder: ${PROJECT_NAME}"
echo "  Project:       ${PROJECT_DIR}"
echo "  Variant:       ${VARIANT}"
echo "  Module:        ${MODULE}"
echo "  Clean:         ${DO_CLEAN}"
echo "  Smoke test:    ${DO_SMOKE}"
echo "  Install:       ${DO_INSTALL}"
echo "  CI mode:       ${CI_MODE}"
echo ""

# =============================================================================
# PREREQUISITE CHECKS
# =============================================================================
header "Checking prerequisites"

MISSING=()
FIXES=()
APT_PACKAGES=()

# ── Operating system ────────────────────────────────────────────────────────
if [[ "$(uname -s)" != "Linux" ]]; then
    error "A .deb can only be built on Linux (this is $(uname -s))."
    fix "Run this script on Ubuntu or Debian, on the architecture the package is for."
    exit 1
fi
if command -v dpkg &>/dev/null; then
    DEB_ARCH="$(dpkg --print-architecture)"
    info "System: $(. /etc/os-release 2>/dev/null && echo "${PRETTY_NAME:-Linux}"), ${DEB_ARCH}"
else
    DEB_ARCH=""
    fail_check "dpkg not found: this is not a Debian-based system" \
        "Build on Ubuntu or Debian. Other distributions need another package format (TargetFormat.Rpm, TargetFormat.AppImage)."
fi

# ── Desktop module ──────────────────────────────────────────────────────────
MODULE_BUILD_FILE="${MODULE}/build.gradle.kts"
if [[ ! -f "$MODULE_BUILD_FILE" ]]; then
    fail_check "Desktop module not found: ${MODULE_BUILD_FILE}" \
        "The Linux app is built from a Compose Multiplatform desktop module, which this project doesn't have yet.
           Create it (--help shows what it must declare), or pass --module <dir>."
elif ! grep -q 'nativeDistributions' "$MODULE_BUILD_FILE"; then
    fail_check "${MODULE_BUILD_FILE} has no nativeDistributions block" \
        "Add compose.desktop { application { nativeDistributions { targetFormats(TargetFormat.Deb) … } } }
           (--help shows the full block)."
else
    info "Desktop module: ${MODULE}/"
fi

# ── JDK with jpackage ───────────────────────────────────────────────────────
java_major() {
    "$1/bin/java" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1
}

# A usable JDK has the compiler and both packaging tools, at the required version.
is_packaging_jdk() {
    local home="$1" major
    [[ -x "$home/bin/java" && -x "$home/bin/javac" && -x "$home/bin/jlink" && -x "$home/bin/jpackage" ]] || return 1
    major="$(java_major "$home")"
    [[ -n "$major" && "$major" -ge "$REQUIRED_JAVA" ]]
}

jdk_candidates() {
    [[ -n "${JAVA_HOME:-}" ]] && echo "$JAVA_HOME"
    if command -v java &>/dev/null; then
        dirname "$(dirname "$(readlink -f "$(command -v java)")")"
    fi
    local d
    for d in "$HOME/.sdkman/candidates/java/current" /usr/lib/jvm/* "$HOME"/.jdks/*; do
        [[ -d "$d" ]] && echo "$d"
    done
    return 0
}

info "Required: JDK ${REQUIRED_JAVA}+ with jlink and jpackage"
JDK_HOME=""
while IFS= read -r candidate; do
    if is_packaging_jdk "$candidate"; then
        JDK_HOME="$candidate"
        break
    fi
done < <(jdk_candidates)

if [[ -n "$JDK_HOME" ]]; then
    info "JDK: Java $(java_major "$JDK_HOME") at ${JDK_HOME}"
    if [[ "${JAVA_HOME:-}" != "$JDK_HOME" ]]; then
        [[ -n "${JAVA_HOME:-}" ]] && warn "  JAVA_HOME (${JAVA_HOME}) can't package; using the JDK above for this build."
        export JAVA_HOME="$JDK_HOME"
    fi
    export PATH="${JAVA_HOME}/bin:${PATH}"
else
    fail_check "No JDK ${REQUIRED_JAVA}+ with javac, jlink and jpackage found (a JRE is not enough)" \
        "Install a full JDK, or point JAVA_HOME at one."
    APT_PACKAGES+=("openjdk-21-jdk")
fi

# ── Packaging tools ─────────────────────────────────────────────────────────
# Usage: need_tool <command> <apt package> <what uses it>
need_tool() {
    if command -v "$1" &>/dev/null; then
        info "$1: $(command -v "$1")"
    else
        fail_check "$1 not found ($3)" "Install the '$2' package."
        APT_PACKAGES+=("$2")
    fi
}
need_tool fakeroot fakeroot "jpackage builds the .deb with it"
need_tool dpkg-deb dpkg "jpackage builds the .deb with it"
need_tool objcopy binutils "jlink strips the bundled Java runtime with it"

# ── Gradle wrapper ──────────────────────────────────────────────────────────
if [[ ! -f ./gradlew ]]; then
    fail_check "Gradle wrapper (gradlew) not found in ${PROJECT_DIR}" \
        "Run the script from a full checkout of the repository."
elif [[ ! -x ./gradlew ]]; then
    chmod +x ./gradlew
    info "Gradle wrapper: made executable"
else
    info "Gradle wrapper: ok"
fi

# ── Smoke test and install tools (only when asked for) ──────────────────────
SMOKE_RUNNER=()
if $DO_SMOKE; then
    if [[ -n "${DISPLAY:-}" || -n "${WAYLAND_DISPLAY:-}" ]]; then
        info "Smoke test: on the current display"
    elif command -v xvfb-run &>/dev/null; then
        SMOKE_RUNNER=(xvfb-run -a)
        info "Smoke test: no display, using xvfb-run"
    else
        fail_check "--smoke-test needs a display or xvfb-run" "Install the 'xvfb' package, or run from a desktop session."
        APT_PACKAGES+=("xvfb")
    fi
fi

SUDO=()
if $DO_INSTALL; then
    if ! command -v apt-get &>/dev/null; then
        fail_check "--install needs apt-get" "Install the package by hand: sudo dpkg -i release/<file>.deb"
    elif [[ "$(id -u)" -ne 0 ]]; then
        if ! command -v sudo &>/dev/null; then
            fail_check "--install needs root or sudo" "Run the script as root, or install sudo."
        elif $CI_MODE; then
            # No terminal in CI: fail instead of waiting for a password.
            SUDO=(sudo -n)
        else
            SUDO=(sudo)
        fi
    fi
fi

# ── Report ──────────────────────────────────────────────────────────────────
if [[ ${#MISSING[@]} -gt 0 ]]; then
    echo ""
    error "${#MISSING[@]} prerequisite(s) missing:"
    for i in "${!MISSING[@]}"; do
        echo -e "  ${RED}✗${NC} ${MISSING[$i]}"
        fix "${FIXES[$i]}"
    done
    if [[ ${#APT_PACKAGES[@]} -gt 0 ]]; then
        echo ""
        echo "  Install everything at once:"
        echo "    sudo apt install ${APT_PACKAGES[*]}"
    fi
    exit 1
fi
success "All prerequisites met"

# =============================================================================
# BUILD
# =============================================================================
if [[ "$VARIANT" == "release" ]]; then
    GRADLE_TASK=":${MODULE}:packageReleaseDeb"
    DEB_DIR="${MODULE}/build/compose/binaries/main-release/deb"
else
    GRADLE_TASK=":${MODULE}:packageDeb"
    DEB_DIR="${MODULE}/build/compose/binaries/main/deb"
fi

GIT_HASH=$(git -C "$PROJECT_DIR" rev-parse --short=7 HEAD 2>/dev/null || echo "dev")
info "Git hash: ${GIT_HASH}"

GRADLE_ARGS=(-PgitHash="$GIT_HASH" --no-daemon --warning-mode=all --build-cache)
$CI_MODE && GRADLE_ARGS+=(--console=plain)
$DO_REFRESH && GRADLE_ARGS+=(--refresh-dependencies)

if $DO_CLEAN; then
    header "Cleaning previous build artifacts"
    ./gradlew ":${MODULE}:clean" "${GRADLE_ARGS[@]}"
fi

header "Building ${VARIANT^} .deb"
BUILD_START=$SECONDS

# A package left by an earlier build (another version or hash) must not be picked up below.
rm -f "${DEB_DIR}"/*.deb

./gradlew "$GRADLE_TASK" "${GRADLE_ARGS[@]}" \
    || {
        error "Gradle build failed."
        fix "Common causes and solutions:
           • jpackage failed → its own output is in:
               ${MODULE}/build/compose/logs/
           • Release only: ProGuard removed or couldn't find a class → add a rule to the
               module's ProGuard file, or check the debug variant first:
               $0 --variant debug
           • Could not find some .jar of a library that exists → a download failed earlier
               and Gradle remembers it as missing:
               $0 --variant ${VARIANT} --refresh-deps
           • Dependency resolution failed → check network/proxy:
               ./gradlew $GRADLE_TASK --info
           • Out of memory → increase heap in gradle.properties:
               org.gradle.jvmargs=-Xmx4096m"
        exit 1
    }

BUILD_DURATION=$((SECONDS - BUILD_START))

# =============================================================================
# VERIFY & COLLECT ARTIFACT
# =============================================================================
header "Checking the package"

shopt -s nullglob
DEBS=("${DEB_DIR}"/*.deb)
shopt -u nullglob
if [[ ${#DEBS[@]} -ne 1 ]]; then
    error "Expected one .deb in ${DEB_DIR}, found ${#DEBS[@]}."
    ls -la "$DEB_DIR" 2>/dev/null || echo "  (directory does not exist)"
    exit 1
fi
DEB_SRC="${DEBS[0]}"

PKG_NAME="$(dpkg-deb -f "$DEB_SRC" Package)"
PKG_VERSION="$(dpkg-deb -f "$DEB_SRC" Version)"
PKG_ARCH="$(dpkg-deb -f "$DEB_SRC" Architecture)"
PKG_INSTALLED_KB="$(dpkg-deb -f "$DEB_SRC" Installed-Size)"
PKG_DEPENDS="$(dpkg-deb -f "$DEB_SRC" Depends)"
PKG_MAINTAINER="$(dpkg-deb -f "$DEB_SRC" Maintainer)"
PKG_FILES="$(dpkg-deb --contents "$DEB_SRC" | awk '{ print $6 }')"

CHECK_FAILED=false
check_pkg() {
    if eval "$2"; then
        info "$1"
    else
        error "$1: failed"
        CHECK_FAILED=true
    fi
}
LAUNCHER="$(grep -E '^\./opt/[^/]+/bin/[^/]+$' <<<"$PKG_FILES" | head -1 || true)"
DESKTOP_ENTRY="$(grep -E '\.desktop$' <<<"$PKG_FILES" | head -1 || true)"

check_pkg "Package name and version are set (${PKG_NAME} ${PKG_VERSION})" '[[ -n "$PKG_NAME" && -n "$PKG_VERSION" ]]'
check_pkg "Architecture matches this machine (${PKG_ARCH})" '[[ "$PKG_ARCH" == "$DEB_ARCH" ]]'
check_pkg "Launcher is in the package (${LAUNCHER#.})" '[[ -n "$LAUNCHER" ]]'
check_pkg "Menu entry is in the package (${DESKTOP_ENTRY#.})" '[[ -n "$DESKTOP_ENTRY" ]]'
check_pkg "Java runtime is bundled" 'grep -q "/lib/runtime/lib/libjvm.so$\|/lib/runtime/lib/server/libjvm.so$" <<<"$PKG_FILES"'
if $CHECK_FAILED; then
    error "The package is incomplete: ${DEB_SRC}"
    exit 1
fi
if [[ "$PKG_MAINTAINER" == Unknown* || "$PKG_MAINTAINER" == *example.com* ]]; then
    warn "Maintainer is a placeholder (${PKG_MAINTAINER}): set linux { debMaintainer } before publishing."
fi

RELEASE_DIR="./release"
mkdir -p "$RELEASE_DIR"
# Both variants have the same package name and version, so the debug file is marked.
DEB_DST="${RELEASE_DIR}/$(basename "$DEB_SRC" .deb)"
[[ "$VARIANT" == "debug" ]] && DEB_DST+="-debug"
DEB_DST+=".deb"
cp "$DEB_SRC" "$DEB_DST"
info "Package ready: ${DEB_DST}"

# =============================================================================
# OPTIONAL: SMOKE TEST
# =============================================================================
if $DO_SMOKE; then
    header "Smoke test"
    SMOKE_DIR="$(mktemp -d)"
    trap 'rm -rf "$SMOKE_DIR"' EXIT
    dpkg-deb -x "$DEB_DST" "$SMOKE_DIR/root"
    SMOKE_BIN="$SMOKE_DIR/root/${LAUNCHER#./}"
    SMOKE_LOG="$SMOKE_DIR/app.log"

    info "Starting ${LAUNCHER#.} for ${SMOKE_SECONDS}s..."
    # setsid gives the app (and xvfb-run, if used) its own process group, so all of it can be stopped.
    setsid "${SMOKE_RUNNER[@]}" "$SMOKE_BIN" >"$SMOKE_LOG" 2>&1 &
    SMOKE_PID=$!
    SMOKE_ALIVE=true
    for _ in $(seq "$SMOKE_SECONDS"); do
        sleep 1
        if ! kill -0 "$SMOKE_PID" 2>/dev/null; then
            SMOKE_ALIVE=false
            break
        fi
    done

    if $SMOKE_ALIVE; then
        kill -TERM -- "-$SMOKE_PID" 2>/dev/null || true
        wait "$SMOKE_PID" 2>/dev/null || true
        if grep -qE 'Exception in thread|Error: |UnsatisfiedLinkError' "$SMOKE_LOG"; then
            error "The app stayed up but logged an error:"
            sed 's/^/    /' "$SMOKE_LOG" | head -40
            exit 1
        fi
        success "App started from the package and ran for ${SMOKE_SECONDS}s"
    else
        SMOKE_EXIT=0
        wait "$SMOKE_PID" || SMOKE_EXIT=$?
        error "The app exited after start (exit code ${SMOKE_EXIT}). Its output:"
        sed 's/^/    /' "$SMOKE_LOG" | head -40
        fix "A class missing only in the release variant points at ProGuard rules; a missing .so at a
           library that is not in the package's Depends."
        exit 1
    fi
fi

# ── Build summary ───────────────────────────────────────────────────────────
DEB_SIZE=$(du -h "$DEB_DST" | cut -f1)
DEB_SHA256=$(sha256sum "$DEB_DST" | cut -d' ' -f1)

header "Build Summary"
echo "  Package:      ${DEB_DST}"
echo "  Name:         ${PKG_NAME}"
echo "  Version:      ${PKG_VERSION}"
echo "  Architecture: ${PKG_ARCH}"
echo "  Size:         ${DEB_SIZE} (installed: $((PKG_INSTALLED_KB / 1024)) MB)"
echo "  SHA256:       ${DEB_SHA256:0:16}..."
echo "  Duration:     ${BUILD_DURATION}s"
echo "  Variant:      ${VARIANT}"
echo "  Depends:      ${PKG_DEPENDS}"
echo ""
echo "  Install:      sudo apt install ${DEB_DST}"
echo "  Remove:       sudo apt remove ${PKG_NAME}"
echo ""

success ".deb built successfully: ${DEB_DST}"

# =============================================================================
# OPTIONAL: INSTALL
# =============================================================================
if $DO_INSTALL; then
    header "Installing ${PKG_NAME} with apt"
    # apt needs a path with a slash to treat the argument as a file; --reinstall replaces the same version.
    APT_FLAGS=(-y --reinstall)
    INSTALLED="$(dpkg-query -W -f='${Status} ${Version}' "$PKG_NAME" 2>/dev/null)" || INSTALLED=""
    if [[ "$INSTALLED" == "install ok installed "* ]] \
        && dpkg --compare-versions "${INSTALLED##* }" gt "$PKG_VERSION"; then
        # jpackage on another JDK may have written a version that sorts higher (0.1.0-1 above 0.1.0).
        warn "The installed ${PKG_NAME} ${INSTALLED##* } sorts above this build's ${PKG_VERSION}; replacing it anyway."
        APT_FLAGS+=(--allow-downgrades)
    fi
    APT_LOG="$(mktemp --suffix=-apt.log)"
    INSTALL_START=$(date +%s)
    "${SUDO[@]}" apt-get install "${APT_FLAGS[@]}" "$DEB_DST" 2>&1 | tee "$APT_LOG" || {
        # apt also configures packages left half-installed by earlier runs (a kernel whose DKMS
        # module fails to build, say) and fails for them even when this package went in fine.
        # The status alone can't tell: a failed reinstall of the same version leaves the old copy
        # "installed", so dpkg must also have written the package's file list during this run.
        PKG_LIST="/var/lib/dpkg/info/${PKG_NAME}.list"
        if [[ "$(dpkg-query -W -f='${Status} ${Version}' "$PKG_NAME" 2>/dev/null)" == "install ok installed ${PKG_VERSION}" ]] \
            && [[ -f "$PKG_LIST" && "$(stat -c %Y "$PKG_LIST")" -ge "$INSTALL_START" ]]; then
            warn "apt reported errors, but ${PKG_NAME} ${PKG_VERSION} itself is installed."
            fix "The errors come from other packages that dpkg could not configure (see the dpkg lines above).
           • List them:        sudo dpkg --audit
           • Fix them, retry:  sudo dpkg --configure -a"
            success "${PKG_NAME} ${PKG_VERSION} installed: start it from the applications menu or with ${LAUNCHER#.}"
            exit 0
        fi
        error "apt install failed. Its errors:"
        # apt's last line is only "dpkg returned an error"; the reason is in the dpkg: and E: lines and the
        # indented lines that follow them.
        APT_ERRORS="$(awk '/^E: |^dpkg(-deb)?: / { keep = 1; print; next } keep && /^ / { print; next } { keep = 0 }' "$APT_LOG")"
        sed 's/^/    /' <<<"${APT_ERRORS:-(no E: or dpkg: lines)}"
        echo "  Package state: $(dpkg-query -W -f='${Status} ${Version}' "$PKG_NAME" 2>&1)"
        echo "  Full apt output: ${APT_LOG}"
        fix "Common solutions:
           • Unmet dependencies → the package was built on a newer distribution than this one;
               rebuild it here, or on the oldest release you support
           • Inspect the package:  dpkg-deb --info ${DEB_DST}"
        exit 1
    }
    rm -f "$APT_LOG"
    success "${PKG_NAME} ${PKG_VERSION} installed: start it from the applications menu or with ${LAUNCHER#.}"
fi

echo ""

