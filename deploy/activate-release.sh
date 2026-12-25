#!/usr/bin/env bash
# Activates a jar of /opt/guillaumedamiens/releases: switches current.jar, restarts the service, waits for its health
# check and goes back to the previous release when it does not answer. With a URL, the jar is downloaded first (from
# the GitHub release, see .github/workflows/deploy.yml) and checked against its SHA-256. Run as the deploy user:
#   ssh deploy@host bash -s -- <jar name> [<url> <sha256>] < deploy/activate-release.sh
set -euo pipefail

SERVICE=guillaumedamiens
APP_DIR=/opt/guillaumedamiens
HEALTH_URL=http://127.0.0.1:8080/api/health
# Releases kept on disk, the active one included
KEEP=5
# Seconds to wait for the answer, a database migration at startup included: cut in its middle, it leaves Liquibase's
# lock behind and no release starts any more (README, "Le verrou de Liquibase")
HEALTH_WAIT=${HEALTH_WAIT:-600}
# Restarts of a service that keeps failing before giving up on it
MAX_RESTARTS=3

release="$APP_DIR/releases/${1:?usage: activate-release.sh <jar name in $APP_DIR/releases> [<url> <sha256>]}"
url=${2:-}
sha256=${3:-}

if [[ -n $url ]]; then
    echo "Downloading $url"
    curl -fsSL --retry 3 --max-time 300 -o "$release.part" "$url"
    if [[ -n $sha256 ]] && ! echo "$sha256  $release.part" | sha256sum -c --quiet; then
        rm -f "$release.part"
        echo "Checksum mismatch for $url" >&2
        exit 1
    fi
    chmod 644 "$release.part"
    mv "$release.part" "$release"
fi
[[ -f $release ]] || { echo "No $release" >&2; exit 1; }
previous=$(readlink -f "$APP_DIR/current.jar" || true)

restart() {
    ln -sfn "$1" "$APP_DIR/current.jar"
    sudo -n /usr/bin/systemctl restart "$SERVICE"
}

state() { systemctl show -p "$1" --value "$SERVICE" 2>/dev/null || true; }

# Waits while the service is starting; not for one that fails and starts again in a loop
healthy() {
    local since=$SECONDS told=$SECONDS restarts
    while ((SECONDS - since < HEALTH_WAIT)); do
        sleep 3
        [[ $(curl -s -m 10 -o /dev/null -w '%{http_code}' "$HEALTH_URL") == 200 ]] && return 0
        restarts=$(state NRestarts)
        if [[ $(state ActiveState) == failed ]] || ((${restarts:-0} >= MAX_RESTARTS)); then
            echo "The service keeps failing (journalctl -u $SERVICE)" >&2
            return 1
        fi
        if ((SECONDS - told >= 30)); then
            told=$SECONDS
            echo "Still starting after $((SECONDS - since)) s"
        fi
    done
    return 1
}

restart "$release"
if healthy; then
    echo "$(basename "$release") is live"
    # The oldest downloaded first, never the one to go back to, however old after a return to an earlier release
    ls -1t "$APP_DIR"/releases/*.jar | grep -vxF -e "$release" -e "${previous:-$release}" | tail -n +$((KEEP - 1)) | xargs -r rm -- || true
    exit 0
fi

echo "$(basename "$release") does not answer" >&2
if [[ -n $previous && -f $previous && $previous != "$release" ]]; then
    echo "Back to $(basename "$previous")" >&2
    restart "$previous"
    healthy || echo "The previous release does not answer either" >&2
fi
exit 1
