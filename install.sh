#!/usr/bin/env sh
set -eu

REPOSITORY="devame/llm-context-tools"
VERSION=${LLM_CONTEXT_VERSION:-latest}
NEXT_PLAID_VERSION="1.7.0"
MODEL_ID="lightonai/LateOn-Code"
MODEL_REVISION="ace431824f35db231178fc602e33296784762a2e"
ROUTER_MODEL_ID="mixedbread-ai/mxbai-edge-colbert-v0-32m"
ROUTER_MODEL_REVISION="bb13a29ec9b1e7edd4ba8f7a0776c48b55cbad66"
DEFAULT_INSTALL_DIR="${HOME}/.local/bin"
INSTALL_DIR=${LLM_CONTEXT_INSTALL_DIR:-"$DEFAULT_INSTALL_DIR"}
MODEL_CACHE_ROOT=${LLM_CONTEXT_MODEL_CACHE:-"${HOME}/.cache/llm-context/models"}
MODEL_DIR="${MODEL_CACHE_ROOT}/lightonai--LateOn-Code/${MODEL_REVISION}"
ROUTER_MODEL_DIR="${MODEL_CACHE_ROOT}/mixedbread-ai--mxbai-edge-colbert-v0-32m/${ROUTER_MODEL_REVISION}"

if [ -n "${LLM_CONTEXT_RELEASE_URL:-}" ]; then
  RELEASE_URL=${LLM_CONTEXT_RELEASE_URL%/}
elif [ "$VERSION" = "latest" ]; then
  RELEASE_URL="https://github.com/${REPOSITORY}/releases/latest/download"
else
  RELEASE_URL="https://github.com/${REPOSITORY}/releases/download/v${VERSION}"
fi

fail() {
  printf 'llm-context installer: %s\n' "$*" >&2
  exit 1
}

command -v java >/dev/null 2>&1 ||
  fail "Java 23 or newer is required but java was not found on PATH"

JAVA_LINE=$(java -version 2>&1 | sed -n '1p')
JAVA_MAJOR=$(printf '%s\n' "$JAVA_LINE" |
  sed -n 's/.*version "\(1\.\)\{0,1\}\([0-9][0-9]*\).*/\2/p')
case "$JAVA_MAJOR" in
  ''|*[!0-9]*) fail "could not determine the Java version from: $JAVA_LINE" ;;
esac
[ "$JAVA_MAJOR" -ge 23 ] ||
  fail "Java 23 or newer is required; found Java $JAVA_MAJOR"

if command -v curl >/dev/null 2>&1; then
  DOWNLOAD_CONNECT_TIMEOUT=${LLM_CONTEXT_DOWNLOAD_CONNECT_TIMEOUT:-20}
  DOWNLOAD_LOW_SPEED_LIMIT=${LLM_CONTEXT_DOWNLOAD_LOW_SPEED_LIMIT:-1024}
  DOWNLOAD_LOW_SPEED_TIME=${LLM_CONTEXT_DOWNLOAD_LOW_SPEED_TIME:-60}
  DOWNLOAD_RETRIES=${LLM_CONTEXT_DOWNLOAD_RETRIES:-3}
  download() {
    url=$1
    output=$2
    printf 'Downloading %s\n' "${url##*/}" >&2
    curl --fail --show-error --location --progress-bar \
      --connect-timeout "$DOWNLOAD_CONNECT_TIMEOUT" \
      --speed-limit "$DOWNLOAD_LOW_SPEED_LIMIT" \
      --speed-time "$DOWNLOAD_LOW_SPEED_TIME" \
      --retry "$DOWNLOAD_RETRIES" \
      --retry-delay 2 \
      --retry-connrefused \
      --output "$output" "$url"
  }
elif command -v wget >/dev/null 2>&1; then
  DOWNLOAD_TIMEOUT=${LLM_CONTEXT_DOWNLOAD_TIMEOUT:-20}
  DOWNLOAD_RETRIES=${LLM_CONTEXT_DOWNLOAD_RETRIES:-3}
  download() {
    url=$1
    output=$2
    printf 'Downloading %s\n' "${url##*/}" >&2
    wget --timeout="$DOWNLOAD_TIMEOUT" \
      --tries="$DOWNLOAD_RETRIES" \
      --waitretry=2 \
      --show-progress \
      --output-document "$output" "$url"
  }
else
  fail "curl or wget is required to download the release"
fi

file_hash() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | sed 's/[[:space:]].*//'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | sed 's/[[:space:]].*//'
  else
    fail "sha256sum or shasum is required to verify downloads"
  fi
}

verify_hash() {
  [ -f "$1" ] && [ "$(file_hash "$1")" = "$2" ]
}

CUDA_MINIMUM_DRIVER="525.60.13"
CUDA_RUNTIME_PACKAGE="cuda-cudart-12-9"
CUDA_LIBRARIES_PACKAGE="cuda-libraries-12-9"
CUDA_CUDNN_PACKAGE="cudnn9-cuda-12"

version_at_least() {
  awk -F. -v actual="$1" -v minimum="$2" '
    BEGIN {
      split(actual, a, ".")
      split(minimum, b, ".")
      for (i = 1; i <= 3; i++) {
        if ((a[i] + 0) > (b[i] + 0)) exit 0
        if ((a[i] + 0) < (b[i] + 0)) exit 1
      }
      exit 0
    }'
}

nvidia_smi_path() {
  if command -v nvidia-smi >/dev/null 2>&1; then
    command -v nvidia-smi
  elif [ -x /usr/lib/wsl/lib/nvidia-smi ]; then
    printf '%s\n' /usr/lib/wsl/lib/nvidia-smi
  fi
}

cuda_library_present() {
  library=$1
  if [ -n "${LLM_CONTEXT_CUDA_LIBRARY_PATHS:-}" ]; then
    old_ifs=$IFS
    IFS=:
    for directory in $LLM_CONTEXT_CUDA_LIBRARY_PATHS; do
      if [ -n "$directory" ] && [ -f "$directory/$library" ]; then
        IFS=$old_ifs
        return 0
      fi
    done
    IFS=$old_ifs
  fi
  for candidate in \
    "/usr/lib/wsl/lib/$library" \
    "/usr/local/cuda/lib64/$library" \
    "/usr/local/cuda/targets/x86_64-linux/lib/$library" \
    "/usr/local/cuda-12.9/lib64/$library" \
    "/usr/local/cuda-12.9/targets/x86_64-linux/lib/$library" \
    "/usr/lib/x86_64-linux-gnu/$library" \
    "/usr/lib64/$library"; do
    if [ -f "$candidate" ]; then
      return 0
    fi
  done
  if command -v ldconfig >/dev/null 2>&1 &&
     ldconfig -p 2>/dev/null | grep -F "$library" >/dev/null 2>&1; then
    return 0
  fi
  return 1
}

cuda_host_preflight() {
  CUDA_NVIDIA_SMI=$(nvidia_smi_path || true)
  CUDA_GPU_NAME=""
  CUDA_DRIVER_VERSION=""
  CUDA_DRIVER_PRESENT=0
  CUDA_DRIVER_COMPATIBLE=0
  CUDA_DEVICE_VISIBLE=0
  CUDA_LIBCUDA_PRESENT=0
  CUDA_RUNTIME_PRESENT=0
  CUDA_LIBRARIES_PRESENT=0
  CUDA_CUDNN_PRESENT=0

  if [ -n "$CUDA_NVIDIA_SMI" ]; then
    CUDA_GPU_INFO=$(
      "$CUDA_NVIDIA_SMI" --query-gpu=name,driver_version \
        --format=csv,noheader,nounits 2>/dev/null | sed -n '1p' || true
    )
    CUDA_GPU_NAME=$(printf '%s\n' "$CUDA_GPU_INFO" | sed 's/,[[:space:]].*//')
    CUDA_DRIVER_VERSION=$(printf '%s\n' "$CUDA_GPU_INFO" |
      sed -n 's/^[^,]*,[[:space:]]*//p')
    if [ -n "$CUDA_GPU_NAME" ] && [ -n "$CUDA_DRIVER_VERSION" ]; then
      CUDA_DRIVER_PRESENT=1
      CUDA_DEVICE_VISIBLE=1
      case "$CUDA_DRIVER_VERSION" in
        *[!0-9.]*|'') ;;
        *)
          if version_at_least "$CUDA_DRIVER_VERSION" "$CUDA_MINIMUM_DRIVER"; then
            CUDA_DRIVER_COMPATIBLE=1
          fi
          ;;
      esac
    fi
  fi

  if [ -e /dev/dxg ] || [ -e /dev/nvidia0 ]; then
    CUDA_DEVICE_VISIBLE=1
  fi
  if cuda_library_present libcuda.so.1; then
    CUDA_LIBCUDA_PRESENT=1
  fi
  if cuda_library_present libcudart.so.12; then
    CUDA_RUNTIME_PRESENT=1
  fi
  if cuda_library_present libcublasLt.so.12 &&
     cuda_library_present libcurand.so.10; then
    CUDA_LIBRARIES_PRESENT=1
  fi
  if cuda_library_present libcudnn.so.9; then
    CUDA_CUDNN_PRESENT=1
  fi

  if [ "$CUDA_DEVICE_VISIBLE" -eq 1 ] &&
     [ "$CUDA_DRIVER_PRESENT" -eq 1 ] &&
     [ "$CUDA_DRIVER_COMPATIBLE" -eq 1 ] &&
     [ "$CUDA_LIBCUDA_PRESENT" -eq 1 ] &&
     [ "$CUDA_RUNTIME_PRESENT" -eq 1 ] &&
     [ "$CUDA_LIBRARIES_PRESENT" -eq 1 ] &&
     [ "$CUDA_CUDNN_PRESENT" -eq 1 ]; then
    CUDA_HOST_READY=1
  else
    CUDA_HOST_READY=0
  fi
}

print_cuda_host_preflight() {
  printf 'GPU preflight: GPU=%s; device=%s; driver=%s (minimum %s); libcuda=%s; CUDA 12 runtime=%s; CUDA libraries=%s; cuDNN 9=%s\n' \
    "${CUDA_GPU_NAME:-not detected}" \
    "$(if [ "$CUDA_DEVICE_VISIBLE" -eq 1 ]; then printf visible; else printf missing; fi)" \
    "${CUDA_DRIVER_VERSION:-not detected}" \
    "$CUDA_MINIMUM_DRIVER" \
    "$(if [ "$CUDA_LIBCUDA_PRESENT" -eq 1 ]; then printf present; else printf missing; fi)" \
    "$(if [ "$CUDA_RUNTIME_PRESENT" -eq 1 ]; then printf present; else printf missing; fi)" \
    "$(if [ "$CUDA_LIBRARIES_PRESENT" -eq 1 ]; then printf present; else printf missing; fi)" \
    "$(if [ "$CUDA_CUDNN_PRESENT" -eq 1 ]; then printf present; else printf missing; fi)"
}

print_cuda_host_actions() {
  if [ "${CUDA_DRIVER_PRESENT}" -eq 0 ]; then
    printf 'Action: install an NVIDIA driver; for WSL install the Windows CUDA-enabled driver, not a Linux driver inside WSL.\n'
  elif [ "${CUDA_DRIVER_COMPATIBLE}" -eq 0 ]; then
    printf 'Action: install/update the NVIDIA driver to %s or newer.\n' \
      "$CUDA_MINIMUM_DRIVER"
  fi
  if [ "$CUDA_LIBCUDA_PRESENT" -eq 0 ]; then
    printf 'Action: expose libcuda.so.1 from the NVIDIA driver to this process.\n'
  fi
  if [ "$CUDA_RUNTIME_PRESENT" -eq 0 ]; then
    printf 'Action: install or expose the CUDA 12 runtime (libcudart.so.12; package %s).\n' \
      "$CUDA_RUNTIME_PACKAGE"
  fi
  if [ "$CUDA_LIBRARIES_PRESENT" -eq 0 ]; then
    printf 'Action: install or expose CUDA 12 math libraries (libcublasLt.so.12 and libcurand.so.10; package %s).\n' \
      "$CUDA_LIBRARIES_PACKAGE"
  fi
  if [ "$CUDA_DEVICE_VISIBLE" -eq 1 ] &&
     [ "$CUDA_DRIVER_PRESENT" -eq 1 ] &&
     [ "$CUDA_DRIVER_COMPATIBLE" -eq 1 ] &&
     [ "$CUDA_CUDNN_PRESENT" -eq 0 ]; then
    printf 'Action: install cuDNN 9 for CUDA 12 (package %s); this installer will install it alongside any missing CUDA runtime.\n' \
      "$CUDA_CUDNN_PACKAGE"
  fi
}

apt_cuda_install_available() {
  command -v apt-get >/dev/null 2>&1 &&
    { [ "$(id -u)" -eq 0 ] || command -v sudo >/dev/null 2>&1; }
}

cuda_sudo_preflight() {
  [ "$(id -u)" -eq 0 ] && return 0
  command -v sudo >/dev/null 2>&1 || {
    printf 'ERROR: sudo is required to install CUDA host packages as a non-root user.\n' >&2
    return 1
  }
  printf '\nSudo authentication is required for CUDA 12/cuDNN 9 installation.\n' >&2
  printf 'Enter your WSL sudo password when prompted.\n' >&2
  sudo -v
}

cuda_apt_package_available() {
  package=$1
  candidate=$(apt-cache policy "$package" 2>/dev/null |
    sed -n 's/^  Candidate: //p' | sed -n '1p')
  [ -n "$candidate" ] && [ "$candidate" != '(none)' ]
}

cuda_keyring_metadata() {
  packages_gz=$1
  command -v gzip >/dev/null 2>&1 || {
    printf 'ERROR: gzip is required to inspect NVIDIA CUDA repository metadata.\n' >&2
    return 1
  }
  metadata=$(gzip -dc "$packages_gz" | awk '
    BEGIN { RS = "" }
    $0 ~ /(^|\n)Package: cuda-keyring(\n|$)/ && !found {
      version = filename = sha256 = ""
      n = split($0, lines, "\n")
      for (i = 1; i <= n; i++) {
        if (lines[i] ~ /^Version: /) { sub(/^Version: /, "", lines[i]); version = lines[i] }
        if (lines[i] ~ /^Filename: /) { sub(/^Filename: /, "", lines[i]); filename = lines[i] }
        if (lines[i] ~ /^SHA256: /) { sub(/^SHA256: /, "", lines[i]); sha256 = lines[i] }
      }
      if (version != "" && filename != "" && sha256 != "") {
        printf "%s\t%s\t%s\n", version, filename, sha256
        found = 1
      }
    }
  ')
  [ -n "$metadata" ] || {
    printf 'ERROR: NVIDIA CUDA repository metadata did not advertise a cuda-keyring package.\n' >&2
    return 1
  }
  printf '%s\n' "$metadata"
}

cuda_install_keyring() {
  repo=$1
  keyring_name=$2
  repo_base="https://developer.download.nvidia.com/compute/cuda/repos/${repo}/x86_64"
  packages_gz="$TEMP_DIR/cuda-${keyring_name}-Packages.gz"
  keyring_deb="$TEMP_DIR/cuda-${keyring_name}-keyring.deb"
  extracted="$TEMP_DIR/cuda-${keyring_name}-keyring"
  key_file="$extracted/usr/share/keyrings/cuda-archive-keyring.gpg"
  destination="/usr/share/keyrings/cuda-${keyring_name}-archive-keyring.gpg"

  printf 'Refreshing NVIDIA %s CUDA repository metadata\n' "$keyring_name"
  download "${repo_base}/Packages.gz" "$packages_gz"
  if ! metadata=$(cuda_keyring_metadata "$packages_gz"); then
    return 1
  fi
  IFS='	' read -r version filename expected_hash <<EOF
$metadata
EOF
  case "$filename" in
    http://*|https://*) keyring_url=$filename ;;
    ./*) keyring_url="${repo_base}/${filename#./}" ;;
    /*) keyring_url="https://developer.download.nvidia.com${filename}" ;;
    *) keyring_url="${repo_base}/${filename}" ;;
  esac
  printf 'Downloading and verifying NVIDIA %s keyring %s\n' "$keyring_name" "$version"
  if [ ! -s "$keyring_deb" ] || [ "$(file_hash "$keyring_deb")" != "$expected_hash" ]; then
    download "$keyring_url" "$keyring_deb"
  fi
  actual_hash=$(file_hash "$keyring_deb")
  [ "$actual_hash" = "$expected_hash" ] || {
    printf 'ERROR: NVIDIA %s keyring checksum mismatch (expected %s, got %s).\n' \
      "$keyring_name" "$expected_hash" "$actual_hash" >&2
    return 1
  }
  command -v dpkg-deb >/dev/null 2>&1 || {
    printf 'ERROR: dpkg-deb is required to extract the NVIDIA CUDA keyring.\n' >&2
    return 1
  }
  mkdir -p "$extracted"
  dpkg-deb -x "$keyring_deb" "$extracted"
  [ -s "$key_file" ] || {
    printf 'ERROR: NVIDIA %s keyring package did not contain its signing key.\n' \
      "$keyring_name" >&2
    return 1
  }
  if [ "$(id -u)" -eq 0 ]; then
    install -m 0644 "$key_file" "$destination"
  else
    sudo install -m 0644 "$key_file" "$destination"
  fi
}

cuda_remove_stale_sources() {
  for source in /etc/apt/sources.list.d/*; do
    [ -f "$source" ] || continue
    if grep -q 'developer.download.nvidia.com/compute/cuda/repos' "$source"; then
      printf 'Removing stale NVIDIA CUDA source %s\n' "${source##*/}"
      if [ "$(id -u)" -eq 0 ]; then
        rm -f -- "$source"
      else
        sudo rm -f -- "$source"
      fi
    fi
  done
}

cuda_write_source() {
  destination=$1
  contents=$2
  temporary="$TEMP_DIR/${destination##*/}.new"
  printf '%s\n' "$contents" >"$temporary"
  if [ "$(id -u)" -eq 0 ]; then
    install -m 0644 "$temporary" "$destination"
  else
    sudo install -m 0644 "$temporary" "$destination"
  fi
}

cuda_configure_apt_repositories() {
  ubuntu_repo=ubuntu2404
  if [ -r /etc/os-release ]; then
    . /etc/os-release
    case "${VERSION_ID:-}" in
      26.04) ubuntu_repo=ubuntu2604 ;;
      24.04) ubuntu_repo=ubuntu2404 ;;
      22.04) ubuntu_repo=ubuntu2204 ;;
      20.04) ubuntu_repo=ubuntu2004 ;;
    esac
  fi
  command -v apt-get >/dev/null 2>&1 || {
    printf 'ERROR: apt-get is required to configure the NVIDIA CUDA apt repository.\n' >&2
    return 1
  }
  command -v apt-cache >/dev/null 2>&1 || {
    printf 'ERROR: apt-cache is required to verify NVIDIA CUDA package candidates.\n' >&2
    return 1
  }
  cuda_remove_stale_sources
  cuda_install_keyring "$ubuntu_repo" ubuntu
  if [ -e /dev/dxg ] || grep -qi microsoft /proc/version 2>/dev/null; then
    cuda_install_keyring wsl-ubuntu wsl
    wsl_repo='deb [signed-by=/usr/share/keyrings/cuda-wsl-archive-keyring.gpg] https://developer.download.nvidia.com/compute/cuda/repos/wsl-ubuntu/x86_64/ /'
    cuda_write_source /etc/apt/sources.list.d/llm-context-cuda-wsl.list "$wsl_repo"
  fi
  cuda_write_source /etc/apt/sources.list.d/llm-context-cuda-ubuntu.list \
    "deb [signed-by=/usr/share/keyrings/cuda-ubuntu-archive-keyring.gpg] https://developer.download.nvidia.com/compute/cuda/repos/${ubuntu_repo}/x86_64/ /"
  if [ "$(id -u)" -eq 0 ]; then
    apt-get update
  else
    sudo apt-get update
  fi
  cuda_apt_package_available "$CUDA_RUNTIME_PACKAGE" || {
    printf 'ERROR: NVIDIA CUDA repository still has no candidate for %s.\n' \
      "$CUDA_RUNTIME_PACKAGE" >&2
    return 1
  }
  cuda_apt_package_available "$CUDA_LIBRARIES_PACKAGE" || {
    printf 'ERROR: NVIDIA CUDA repository still has no candidate for %s.\n' \
      "$CUDA_LIBRARIES_PACKAGE" >&2
    return 1
  }
  cuda_apt_package_available "$CUDA_CUDNN_PACKAGE" || {
    printf 'ERROR: NVIDIA CUDA repository still has no candidate for %s.\n' \
      "$CUDA_CUDNN_PACKAGE" >&2
    return 1
  }
  printf 'NVIDIA CUDA repositories configured; both package candidates are available.\n'
}

run_cuda_install() {
  if [ "$(id -u)" -eq 0 ]; then
    apt-get update && apt-get -y install $CUDA_INSTALL_PACKAGES
  else
    sudo apt-get update && sudo apt-get -y install $CUDA_INSTALL_PACKAGES
  fi
}

read_cuda_install_choice() {
  prompt="NVIDIA GPU and compatible driver detected. Install missing CUDA host packages ($CUDA_INSTALL_PACKAGES) now? [y/N] "
  if [ -r /dev/tty ]; then
    printf '%s' "$prompt" >/dev/tty
    IFS= read -r answer </dev/tty || answer=''
  elif [ -t 0 ]; then
    printf '%s' "$prompt"
    IFS= read -r answer || answer=''
  else
    return 1
  fi
  answer=$(printf '%s' "$answer" | tr '[:upper:]' '[:lower:]')
  [ "$answer" = y ] || [ "$answer" = yes ]
}

maybe_install_cuda_dependencies() {
  [ "$CUDA_DEVICE_VISIBLE" -eq 1 ] &&
    [ "$CUDA_DRIVER_PRESENT" -eq 1 ] &&
    [ "$CUDA_DRIVER_COMPATIBLE" -eq 1 ] &&
    { [ "$CUDA_RUNTIME_PRESENT" -eq 0 ] ||
      [ "$CUDA_LIBRARIES_PRESENT" -eq 0 ] ||
      [ "$CUDA_CUDNN_PRESENT" -eq 0 ]; } || return 0

  CUDA_INSTALL_PACKAGES=""
  if [ "$CUDA_RUNTIME_PRESENT" -eq 0 ]; then
    CUDA_INSTALL_PACKAGES="$CUDA_RUNTIME_PACKAGE"
  fi
  if [ "$CUDA_LIBRARIES_PRESENT" -eq 0 ]; then
    if [ -n "$CUDA_INSTALL_PACKAGES" ]; then
      CUDA_INSTALL_PACKAGES="$CUDA_INSTALL_PACKAGES $CUDA_LIBRARIES_PACKAGE"
    else
      CUDA_INSTALL_PACKAGES="$CUDA_LIBRARIES_PACKAGE"
    fi
  fi
  if [ "$CUDA_CUDNN_PRESENT" -eq 0 ]; then
    if [ -n "$CUDA_INSTALL_PACKAGES" ]; then
      CUDA_INSTALL_PACKAGES="$CUDA_INSTALL_PACKAGES $CUDA_CUDNN_PACKAGE"
    else
      CUDA_INSTALL_PACKAGES="$CUDA_CUDNN_PACKAGE"
    fi
  fi

  if ! apt_cuda_install_available; then
    printf 'CUDA host dependencies are missing, but this installer cannot install the supported Debian/Ubuntu packages (apt-get plus root/sudo required).\n'
    return 0
  fi

  cuda_choice=${LLM_CONTEXT_CUDA_INSTALL:-${LLM_CONTEXT_CUDNN_INSTALL:-prompt}}
  case "$cuda_choice" in
    yes|true|1|YES|TRUE)
      printf 'Installing CUDA host packages: %s...\n' "$CUDA_INSTALL_PACKAGES" ;;
    no|false|0|NO|FALSE)
      printf 'Skipping CUDA host dependency installation by request.\n'
      return 0 ;;
    prompt)
      [ -n "${CI:-}" ] && {
        printf 'CI detected; skipping interactive CUDA host dependency installation. Set LLM_CONTEXT_CUDA_INSTALL=yes to opt in.\n'
        return 0
      }
      read_cuda_install_choice || {
        printf 'Skipping CUDA host dependency installation. Set LLM_CONTEXT_CUDA_INSTALL=yes to install it non-interactively.\n'
        return 0
      } ;;
    *)
      fail 'LLM_CONTEXT_CUDA_INSTALL and LLM_CONTEXT_CUDNN_INSTALL must be prompt, yes, or no' ;;
  esac

  cuda_sudo_preflight || {
    printf 'CUDA host dependency installation was not started; authenticate with sudo and rerun the installer.\n' >&2
    return 0
  }
  if ! cuda_configure_apt_repositories; then
    printf 'CUDA host dependency installation was not started; configure the NVIDIA CUDA repository and rerun the installer.\n' >&2
    return 0
  fi
  if run_cuda_install; then
    printf 'CUDA host dependency installation completed; rerunning GPU preflight.\n'
  else
    printf 'CUDA host dependency installation failed; rerunning GPU preflight before selecting a fallback.\n'
  fi
  cuda_host_preflight
}

TEMP_DIR=$(mktemp -d "${TMPDIR:-/tmp}/llm-context-install.XXXXXX")
cleanup() { rm -rf -- "$TEMP_DIR"; }
trap cleanup EXIT HUP INT TERM

printf 'Downloading llm-context %s...\n' "$VERSION"
download "$RELEASE_URL/llm-context.jar" "$TEMP_DIR/llm-context.jar"
download "$RELEASE_URL/llm-context.jar.sha256" "$TEMP_DIR/llm-context.jar.sha256"
download "$RELEASE_URL/USER-GUIDE.md" "$TEMP_DIR/USER-GUIDE.md"
download "$RELEASE_URL/USER-GUIDE.md.sha256" "$TEMP_DIR/USER-GUIDE.md.sha256"

EXPECTED_HASH=$(sed -n '1{s/[[:space:]].*//;p;}' "$TEMP_DIR/llm-context.jar.sha256")
ACTUAL_HASH=$(file_hash "$TEMP_DIR/llm-context.jar")

[ -n "$EXPECTED_HASH" ] && [ "$EXPECTED_HASH" = "$ACTUAL_HASH" ] ||
  fail "release checksum verification failed"
GUIDE_EXPECTED_HASH=$(sed -n '1{s/[[:space:]].*//;p;}' \
  "$TEMP_DIR/USER-GUIDE.md.sha256")
[ -n "$GUIDE_EXPECTED_HASH" ] &&
  [ "$GUIDE_EXPECTED_HASH" = "$(file_hash "$TEMP_DIR/USER-GUIDE.md")" ] ||
  fail "user guide checksum verification failed"

INSTALL_SEMANTIC=1
case "${LLM_CONTEXT_SKIP_SEMANTIC:-0}" in
  1|true|TRUE|yes|YES) INSTALL_SEMANTIC=0 ;;
esac

RUNTIME_FLAVOR_REQUESTED=${LLM_CONTEXT_ACCELERATOR_PACKAGE:-auto}
case "$RUNTIME_FLAVOR_REQUESTED" in
  cpu|cuda|auto) ;;
  *) fail "LLM_CONTEXT_ACCELERATOR_PACKAGE must be auto, cpu, or cuda" ;;
esac

RUNTIME_FLAVOR=cpu
if [ "$INSTALL_SEMANTIC" -eq 1 ]; then
  case "$(uname -s):$(uname -m)" in
    Linux:x86_64|Linux:amd64)
      if [ "$RUNTIME_FLAVOR_REQUESTED" = "cuda" ]; then
        cuda_host_preflight
        maybe_install_cuda_dependencies
        print_cuda_host_preflight
        [ "$CUDA_HOST_READY" -eq 1 ] || {
          print_cuda_host_actions
          fail "CUDA was requested but the host preflight is incomplete; fix the reported prerequisites or set LLM_CONTEXT_ACCELERATOR_PACKAGE=cpu"
        }
        RUNTIME_FLAVOR=cuda
      elif [ "$RUNTIME_FLAVOR_REQUESTED" = "auto" ]; then
        cuda_host_preflight
        maybe_install_cuda_dependencies
        print_cuda_host_preflight
        if [ "$CUDA_HOST_READY" -eq 1 ]; then
          RUNTIME_FLAVOR=cuda
          printf 'GPU preflight passed; installing the CUDA-enabled semantic runtime.\n'
        else
          printf 'GPU preflight did not pass; installing the CPU semantic runtime.\n'
          print_cuda_host_actions
        fi
      fi
      ;;
    *)
      if [ "$RUNTIME_FLAVOR_REQUESTED" = "cuda" ]; then
        fail "the packaged CUDA runtime is currently available only for Linux x86_64"
      fi
      ;;
  esac
fi

if [ "$RUNTIME_FLAVOR" = "cuda" ]; then
  RUNTIME_SUFFIX="-cuda"
else
  RUNTIME_SUFFIX=""
fi

if [ "$INSTALL_SEMANTIC" -eq 1 ]; then
  case "$(uname -s):$(uname -m)" in
    Linux:x86_64|Linux:amd64)
      NEXT_PLAID_TARGET="x86_64-unknown-linux-gnu" ;;
    Darwin:arm64|Darwin:aarch64)
      NEXT_PLAID_TARGET="aarch64-apple-darwin" ;;
    *)
      fail "LateOn runtime is not packaged for $(uname -s) $(uname -m); rerun with LLM_CONTEXT_SKIP_SEMANTIC=1"
      ;;
  esac
  NEXT_PLAID_ARCHIVE="next-plaid-api-${NEXT_PLAID_VERSION}-${NEXT_PLAID_TARGET}${RUNTIME_SUFFIX}.tar.gz"
  printf 'Downloading NextPlaid API %s for %s...\n' \
    "$NEXT_PLAID_VERSION" "$NEXT_PLAID_TARGET"
  download "$RELEASE_URL/$NEXT_PLAID_ARCHIVE" \
    "$TEMP_DIR/$NEXT_PLAID_ARCHIVE"
  download "$RELEASE_URL/$NEXT_PLAID_ARCHIVE.sha256" \
    "$TEMP_DIR/$NEXT_PLAID_ARCHIVE.sha256"
  NEXT_PLAID_EXPECTED=$(sed -n '1{s/[[:space:]].*//;p;}' \
    "$TEMP_DIR/$NEXT_PLAID_ARCHIVE.sha256")
  [ -n "$NEXT_PLAID_EXPECTED" ] &&
    [ "$NEXT_PLAID_EXPECTED" = "$(file_hash "$TEMP_DIR/$NEXT_PLAID_ARCHIVE")" ] ||
    fail "NextPlaid runtime checksum verification failed"
  mkdir -p "$TEMP_DIR/next-plaid"
  tar -xzf "$TEMP_DIR/$NEXT_PLAID_ARCHIVE" -C "$TEMP_DIR/next-plaid"
  [ -f "$TEMP_DIR/next-plaid/next-plaid-api" ] ||
    fail "NextPlaid runtime archive did not contain next-plaid-api"
  [ -f "$TEMP_DIR/next-plaid/libonnxruntime.so" ] ||
    [ -f "$TEMP_DIR/next-plaid/libonnxruntime.dylib" ] ||
    fail "NextPlaid runtime archive did not contain ONNX Runtime"

  if [ -z "${LLM_CONTEXT_MODEL_MANIFEST:-}" ]; then
  if verify_hash "$MODEL_DIR/model.onnx" \
       "75f8f308994224ac88d580d5a37b68e94bd78be4887b7beb8578ed8b30bad242" &&
     verify_hash "$MODEL_DIR/model_int8.onnx" \
       "a62a88b4e3ebb76e8bc5f0263d17b773c667d27bc73c5120e3131048dd1554ef" &&
     verify_hash "$MODEL_DIR/tokenizer.json" \
       "a388b94942e98e5c661c6c23f919842285738bfd123a0d148dea0c56287505d0" &&
     verify_hash "$MODEL_DIR/config_sentence_transformers.json" \
       "34942289dec20e285b07132aa1d09980ed776a0bc34e531dd7b49c4701876871" &&
     verify_hash "$MODEL_DIR/config.json" \
       "424fa6fedd42b6a78257145a6068c17cc7e67ac5d7cc3c011ed9d8141c9159d4" &&
     verify_hash "$MODEL_DIR/onnx_config.json" \
       "eedf90bb3b71b7500a973e140b72a736c4c5ca4b6746c1f69fcc64b29924a8d5"; then
    MODEL_READY=1
    printf 'Using verified LateOn-Code model snapshot at %s\n' "$MODEL_DIR"
  else
    MODEL_READY=0
    MODEL_URL_BASE=${LLM_CONTEXT_MODEL_URL:-"https://huggingface.co/${MODEL_ID}/resolve/${MODEL_REVISION}"}
    mkdir -p "$TEMP_DIR/model"
    printf 'Downloading pinned LateOn-Code FP32 and INT8 models (about 747 MB)...\n'
    download "$MODEL_URL_BASE/model.onnx?download=true" \
      "$TEMP_DIR/model/model.onnx"
    download "$MODEL_URL_BASE/model_int8.onnx?download=true" \
      "$TEMP_DIR/model/model_int8.onnx"
    download "$MODEL_URL_BASE/tokenizer.json?download=true" \
      "$TEMP_DIR/model/tokenizer.json"
    download "$MODEL_URL_BASE/config_sentence_transformers.json?download=true" \
      "$TEMP_DIR/model/config_sentence_transformers.json"
    download "$MODEL_URL_BASE/config.json?download=true" \
      "$TEMP_DIR/model/config.json"
    download "$MODEL_URL_BASE/onnx_config.json?download=true" \
      "$TEMP_DIR/model/onnx_config.json"
    verify_hash "$TEMP_DIR/model/model.onnx" \
      "75f8f308994224ac88d580d5a37b68e94bd78be4887b7beb8578ed8b30bad242" &&
    verify_hash "$TEMP_DIR/model/model_int8.onnx" \
      "a62a88b4e3ebb76e8bc5f0263d17b773c667d27bc73c5120e3131048dd1554ef" &&
    verify_hash "$TEMP_DIR/model/tokenizer.json" \
      "a388b94942e98e5c661c6c23f919842285738bfd123a0d148dea0c56287505d0" &&
    verify_hash "$TEMP_DIR/model/config_sentence_transformers.json" \
      "34942289dec20e285b07132aa1d09980ed776a0bc34e531dd7b49c4701876871" &&
    verify_hash "$TEMP_DIR/model/config.json" \
      "424fa6fedd42b6a78257145a6068c17cc7e67ac5d7cc3c011ed9d8141c9159d4" &&
    verify_hash "$TEMP_DIR/model/onnx_config.json" \
      "eedf90bb3b71b7500a973e140b72a736c4c5ca4b6746c1f69fcc64b29924a8d5" ||
      fail "LateOn-Code model checksum verification failed"
  fi

  if verify_hash "$ROUTER_MODEL_DIR/model.onnx" \
       "886e3a1638af8222613a8b3baf73520d5ab8c8275fc5ea16e3166982d01df24e" &&
     verify_hash "$ROUTER_MODEL_DIR/model_int8.onnx" \
       "264ba680e960af9fffb4f78c3af1e4ff92520678b8e136c79434d88fb2549e1b" &&
     verify_hash "$ROUTER_MODEL_DIR/tokenizer.json" \
       "594291000b476c98ed600cbb1914ff128c79642a9433aac86213c7a5562d7c1a" &&
     verify_hash "$ROUTER_MODEL_DIR/config_sentence_transformers.json" \
       "0c4eb4090ff55ddee69380ad5ea88a3a89500651996a56953af72bafdb7965b6" &&
     verify_hash "$ROUTER_MODEL_DIR/config.json" \
       "a60a035a715a686dca530cf41da553a571e26ea45288d04d750b9da1a27c268d" &&
     verify_hash "$ROUTER_MODEL_DIR/onnx_config.json" \
       "e10f017e4a8355f6b15f5be5f67295c90d5b25e487568bf0b0d9ee3259dc0eb7"; then
    ROUTER_MODEL_READY=1
    printf 'Using verified Mixedbread query router at %s\n' "$ROUTER_MODEL_DIR"
  else
    ROUTER_MODEL_READY=0
    ROUTER_MODEL_URL_BASE=${LLM_CONTEXT_QUERY_ROUTER_MODEL_URL:-"https://huggingface.co/${ROUTER_MODEL_ID}/resolve/${ROUTER_MODEL_REVISION}"}
    mkdir -p "$TEMP_DIR/router-model"
    printf 'Downloading pinned Mixedbread FP32 and INT8 query router (about 165 MB)...\n'
    download "$ROUTER_MODEL_URL_BASE/model.onnx?download=true" \
      "$TEMP_DIR/router-model/model.onnx"
    download "$ROUTER_MODEL_URL_BASE/model_int8.onnx?download=true" \
      "$TEMP_DIR/router-model/model_int8.onnx"
    download "$ROUTER_MODEL_URL_BASE/tokenizer.json?download=true" \
      "$TEMP_DIR/router-model/tokenizer.json"
    download "$ROUTER_MODEL_URL_BASE/config_sentence_transformers.json?download=true" \
      "$TEMP_DIR/router-model/config_sentence_transformers.json"
    download "$ROUTER_MODEL_URL_BASE/config.json?download=true" \
      "$TEMP_DIR/router-model/config.json"
    download "$ROUTER_MODEL_URL_BASE/onnx_config.json?download=true" \
      "$TEMP_DIR/router-model/onnx_config.json"
    verify_hash "$TEMP_DIR/router-model/model.onnx" \
      "886e3a1638af8222613a8b3baf73520d5ab8c8275fc5ea16e3166982d01df24e" &&
    verify_hash "$TEMP_DIR/router-model/model_int8.onnx" \
      "264ba680e960af9fffb4f78c3af1e4ff92520678b8e136c79434d88fb2549e1b" &&
    verify_hash "$TEMP_DIR/router-model/tokenizer.json" \
      "594291000b476c98ed600cbb1914ff128c79642a9433aac86213c7a5562d7c1a" &&
    verify_hash "$TEMP_DIR/router-model/config_sentence_transformers.json" \
      "0c4eb4090ff55ddee69380ad5ea88a3a89500651996a56953af72bafdb7965b6" &&
    verify_hash "$TEMP_DIR/router-model/config.json" \
      "a60a035a715a686dca530cf41da553a571e26ea45288d04d750b9da1a27c268d" &&
    verify_hash "$TEMP_DIR/router-model/onnx_config.json" \
      "e10f017e4a8355f6b15f5be5f67295c90d5b25e487568bf0b0d9ee3259dc0eb7" ||
      fail "Mixedbread query-router model checksum verification failed"
  fi
  else
    MODEL_READY=1
    ROUTER_MODEL_READY=1
  fi
fi

mkdir -p "$INSTALL_DIR"
cp "$TEMP_DIR/llm-context.jar" "$INSTALL_DIR/.llm-context.jar.new"
mv -f "$INSTALL_DIR/.llm-context.jar.new" "$INSTALL_DIR/llm-context.jar"
cp "$TEMP_DIR/USER-GUIDE.md" "$INSTALL_DIR/.USER-GUIDE.md.new"
mv -f "$INSTALL_DIR/.USER-GUIDE.md.new" "$INSTALL_DIR/USER-GUIDE.md"

cat >"$INSTALL_DIR/.llm-context.new" <<'LAUNCHER'
#!/usr/bin/env sh
set -eu
SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
LLM_CONTEXT_INSTALL_DIR="$SCRIPT_DIR"
LLM_CONTEXT_MODEL_REGISTRY="$SCRIPT_DIR/models.edn"
export LLM_CONTEXT_INSTALL_DIR
export LLM_CONTEXT_MODEL_REGISTRY
JAR_PATH="$SCRIPT_DIR/llm-context.jar"
if [ "${LLM_CONTEXT_NO_FAST_PATH:-0}" != "1" ] && [ "${LLM_CONTEXT_MODE:-}" != "local" ] && command -v python3 >/dev/null 2>&1; then
  exec python3 -c '
import json, os, re, socket, sys

jar_path = sys.argv[1]
args = sys.argv[2:]

def fallback():
    os.execvp("java", ["java", "--enable-native-access=ALL-UNNAMED", "-XX:TieredStopAtLevel=1", "-jar", jar_path, *args])

if os.environ.get("LLM_CONTEXT_MODE", "").strip().lower() == "local":
    fallback()

i = 0
local_flag = False
help_flag = False
cmd = None
cmd_args = []
n = len(args)
while i < n:
    a = args[i]
    if a in ("-C", "--project"):
        if i + 1 >= n:
            fallback()
        i += 2
    elif a == "--local":
        local_flag = True
        i += 1
    elif a in ("--global", "--no-autostart", "-q", "--quiet"):
        i += 1
    elif a == "--repo-id":
        if i + 1 >= n:
            fallback()
        i += 2
    elif a in ("-h", "--help"):
        help_flag = True
        i += 1
    elif cmd is None:
        cmd = a
        i += 1
    else:
        cmd_args.append(a)
        i += 1

if local_flag:
    fallback()

eff_cmd = "help" if (help_flag or cmd is None) else cmd
subcmd = cmd_args[0] if cmd_args else None

if eff_cmd in ("help", "version", "query", "context", "stats", "entry-points", "side-effects"):
    pass
elif eff_cmd in ("export", "summary"):
    if any(x in ("--output", "-o") or x.startswith("--output=") for x in cmd_args):
        fallback()
elif eff_cmd == "semantic" and subcmd in (None, "status", "failures", "dirty") and "--watch" not in cmd_args:
    pass
elif eff_cmd == "service" and subcmd in (None, "status"):
    pass
else:
    fallback()

rt_env = (os.environ.get("LLM_CONTEXT_RUNTIME_DIR") or "").strip()
xdg_rt = (os.environ.get("XDG_RUNTIME_DIR") or "").strip()
if rt_env:
    runtime_dir = os.path.abspath(rt_env)
elif xdg_rt:
    runtime_dir = os.path.join(os.path.abspath(xdg_rt), "llm-context")
else:
    runtime_dir = os.path.join(os.path.expanduser("~"), ".local", "state", "llm-context")

desc_path = os.path.join(runtime_dir, "service.edn")
try:
    with open(desc_path, "r", encoding="utf-8") as f:
        text = f.read()
    if not re.search(r":transport\s+:unix\b", text):
        fallback()
    m_pv = re.search(r":protocol-version\s+(\d+)", text)
    m_sa = re.search(r":started-at\s+(\d+)", text)
    m_pid = re.search(r":pid\s+(\d+)", text)
    m_tok = re.search(r":token\s+\"([^\"\\]*(?:\\.[^\"\\]*)*)\"", text)
    m_sock = re.search(r"(?::socket-path|:socket)\s+\"([^\"\\]*(?:\\.[^\"\\]*)*)\"", text)
    if not (m_pv and m_sa and m_pid and m_tok and m_sock):
        fallback()
    if int(m_pv.group(1)) != 2:
        fallback()
    if int(os.path.getmtime(jar_path) * 1000) > int(m_sa.group(1)):
        fallback()
    data_env = (os.environ.get("LLM_CONTEXT_DATA_DIR") or "").strip()
    if data_env:
        m_dd = re.search(r":data-dir\s+\"([^\"\\]*(?:\\.[^\"\\]*)*)\"", text)
        if not m_dd or os.path.abspath(json.loads("\"" + m_dd.group(1) + "\"")) != os.path.abspath(data_env):
            fallback()
    os.kill(int(m_pid.group(1)), 0)
    token = json.loads("\"" + m_tok.group(1) + "\"")
    sock_path = json.loads("\"" + m_sock.group(1) + "\"")
    payload = (
        "{:op :cli-fast :protocol-version 2 :token " + json.dumps(token) +
        " :cwd " + json.dumps(os.getcwd()) +
        " :args [" + " ".join(json.dumps(x) for x in args) + "]}\n"
    ).encode("utf-8")
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(30.0)
    s.connect(sock_path)
    s.sendall(payload)
    buf = bytearray()
    while True:
        chunk = s.recv(65536)
        if not chunk:
            break
        nl = chunk.find(b"\n")
        if nl != -1:
            buf.extend(chunk[:nl])
            break
        buf.extend(chunk)
    s.close()
    resp = json.loads(buf.decode("utf-8"))
except socket.timeout:
    sys.stderr.write("Global daemon request timed out after 30000 ms\n")
    sys.stderr.flush()
    sys.exit(1)
except Exception:
    fallback()

if resp.get("fallback") or "exit-code" not in resp:
    fallback()

out = resp.get("stdout")
err = resp.get("stderr")
if out:
    sys.stdout.write(out)
    sys.stdout.flush()
if err:
    sys.stderr.write(err)
    sys.stderr.flush()
elif resp.get("error"):
    sys.stderr.write(str(resp["error"]) + "\n")
    sys.stderr.flush()
sys.exit(int(resp["exit-code"]))
' "$JAR_PATH" "$@"
fi
exec java --enable-native-access=ALL-UNNAMED -XX:TieredStopAtLevel=1 -jar "$JAR_PATH" "$@"
LAUNCHER
chmod 755 "$INSTALL_DIR/.llm-context.new"
mv -f "$INSTALL_DIR/.llm-context.new" "$INSTALL_DIR/llm-context"

if [ "$INSTALL_SEMANTIC" -eq 1 ]; then
  cp "$TEMP_DIR/next-plaid/next-plaid-api" \
    "$INSTALL_DIR/.next-plaid-api.new"
  chmod 755 "$INSTALL_DIR/.next-plaid-api.new"
  mv -f "$INSTALL_DIR/.next-plaid-api.new" \
    "$INSTALL_DIR/next-plaid-api"
  if [ -f "$TEMP_DIR/next-plaid/libonnxruntime.so" ]; then
    cp "$TEMP_DIR/next-plaid/libonnxruntime.so" \
      "$INSTALL_DIR/libonnxruntime.so"
  fi
  for provider in "$TEMP_DIR/next-plaid"/libonnxruntime_providers_*.so; do
    [ -f "$provider" ] || continue
    cp "$provider" "$INSTALL_DIR/$(basename "$provider")"
  done
  if [ -f "$TEMP_DIR/next-plaid/libonnxruntime.dylib" ]; then
    cp "$TEMP_DIR/next-plaid/libonnxruntime.dylib" \
      "$INSTALL_DIR/libonnxruntime.dylib"
  fi
  if [ -f "$TEMP_DIR/next-plaid/next-plaid-LICENSE" ]; then
    cp "$TEMP_DIR/next-plaid/next-plaid-LICENSE" \
      "$INSTALL_DIR/next-plaid-LICENSE"
  fi
  if [ -f "$TEMP_DIR/next-plaid/onnxruntime-LICENSE" ]; then
    cp "$TEMP_DIR/next-plaid/onnxruntime-LICENSE" \
      "$INSTALL_DIR/onnxruntime-LICENSE"
  fi
  if [ -f "$TEMP_DIR/next-plaid/onnxruntime-ThirdPartyNotices.txt" ]; then
    cp "$TEMP_DIR/next-plaid/onnxruntime-ThirdPartyNotices.txt" \
      "$INSTALL_DIR/onnxruntime-ThirdPartyNotices.txt"
  fi

  if [ "$MODEL_READY" -eq 0 ]; then
    MODEL_PARENT=$(dirname "$MODEL_DIR")
    MODEL_STAGED="${MODEL_DIR}.new.$$"
    MODEL_BACKUP="${MODEL_DIR}.previous.$$"
    mkdir -p "$MODEL_PARENT"
    mkdir "$MODEL_STAGED"
    cp "$TEMP_DIR/model/"* "$MODEL_STAGED/"
    if [ -d "$MODEL_DIR" ]; then
      mv "$MODEL_DIR" "$MODEL_BACKUP"
    fi
    if mv "$MODEL_STAGED" "$MODEL_DIR"; then
      if [ -d "$MODEL_BACKUP" ]; then
        rm -rf -- "$MODEL_BACKUP"
      fi
    else
      if [ -d "$MODEL_BACKUP" ]; then
        mv "$MODEL_BACKUP" "$MODEL_DIR"
      fi
      fail "could not install the LateOn-Code model snapshot"
    fi
  fi
  if [ "$ROUTER_MODEL_READY" -eq 0 ]; then
    ROUTER_MODEL_PARENT=$(dirname "$ROUTER_MODEL_DIR")
    ROUTER_MODEL_STAGED="${ROUTER_MODEL_DIR}.new.$$"
    ROUTER_MODEL_BACKUP="${ROUTER_MODEL_DIR}.previous.$$"
    mkdir -p "$ROUTER_MODEL_PARENT"
    mkdir "$ROUTER_MODEL_STAGED"
    cp "$TEMP_DIR/router-model/"* "$ROUTER_MODEL_STAGED/"
    if [ -d "$ROUTER_MODEL_DIR" ]; then
      mv "$ROUTER_MODEL_DIR" "$ROUTER_MODEL_BACKUP"
    fi
    if mv "$ROUTER_MODEL_STAGED" "$ROUTER_MODEL_DIR"; then
      if [ -d "$ROUTER_MODEL_BACKUP" ]; then
        rm -rf -- "$ROUTER_MODEL_BACKUP"
      fi
    else
      if [ -d "$ROUTER_MODEL_BACKUP" ]; then
        mv "$ROUTER_MODEL_BACKUP" "$ROUTER_MODEL_DIR"
      fi
      fail "could not install the Mixedbread query-router model snapshot"
    fi
  fi
fi

MODEL_ROLES=${LLM_CONTEXT_MODEL_ROLES:-}
if [ -z "$MODEL_ROLES" ] && [ "$INSTALL_SEMANTIC" -eq 1 ]; then
  MODEL_ROLES="semantic-retriever,query-router-reranker"
fi
if [ -n "$MODEL_ROLES" ]; then
  set -- models install --cache "$MODEL_CACHE_ROOT" \
    --registry "$INSTALL_DIR/models.edn" --roles "$MODEL_ROLES"
  if [ -n "${LLM_CONTEXT_MODEL_MANIFEST:-}" ]; then
    [ -n "${LLM_CONTEXT_MODEL_MANIFEST_SHA256:-}" ] ||
      fail "LLM_CONTEXT_MODEL_MANIFEST_SHA256 is required for a custom model manifest"
    set -- "$@" --manifest "$LLM_CONTEXT_MODEL_MANIFEST" \
      --manifest-sha256 "$LLM_CONTEXT_MODEL_MANIFEST_SHA256"
  fi
  java --enable-native-access=ALL-UNNAMED -jar "$INSTALL_DIR/llm-context.jar" "$@"
fi

INSTALLED_VERSION=$("$INSTALL_DIR/llm-context" version)
printf 'Installed llm-context %s at %s\n' "$INSTALLED_VERSION" "$INSTALL_DIR/llm-context"
printf 'Installed user guide at %s\n' "$INSTALL_DIR/USER-GUIDE.md"
if [ "$INSTALL_SEMANTIC" -eq 1 ]; then
  printf 'Installed NextPlaid API %s, LateOn-Code at %s, and query router at %s\n' \
    "$NEXT_PLAID_VERSION" "$MODEL_DIR" "$ROUTER_MODEL_DIR"
fi
printf 'Run %s setup to inspect GPU/CUDA prerequisites, or %s doctor to check the complete installation.\n' \
  "$INSTALL_DIR/llm-context" "$INSTALL_DIR/llm-context"

case ":${PATH}:" in
  *":${INSTALL_DIR}:"*) ;;
  *)
    if [ "$INSTALL_DIR" = "$DEFAULT_INSTALL_DIR" ] &&
       [ "${LLM_CONTEXT_SKIP_PATH_UPDATE:-0}" != "1" ]; then
      case "${SHELL:-}" in
        */zsh) PROFILE_FILE="${HOME}/.zprofile" ;;
        */bash)
          if [ "$(uname -s)" = "Darwin" ]; then
            PROFILE_FILE="${HOME}/.bash_profile"
          else
            PROFILE_FILE="${HOME}/.profile"
          fi
          ;;
        *) PROFILE_FILE="${HOME}/.profile" ;;
      esac
      if ! grep -F 'export PATH="$HOME/.local/bin:$PATH"' "$PROFILE_FILE" \
           >/dev/null 2>&1; then
        printf '\n# Added by llm-context installer\nexport PATH="$HOME/.local/bin:$PATH"\n' \
          >>"$PROFILE_FILE"
      fi
      printf 'Added %s to PATH in %s; open a new terminal to use it.\n' \
        "$INSTALL_DIR" "$PROFILE_FILE"
    else
      printf 'Add %s to PATH to run llm-context from any directory.\n' "$INSTALL_DIR"
    fi
    ;;
esac
