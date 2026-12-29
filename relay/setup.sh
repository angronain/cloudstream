#!/bin/bash
# Puts the relay online on your own free Cloudflare account, makes its key and copies the address for CloudStream's
# settings. Run it again to update the relay, or with --new-key to take the old key back.
set -euo pipefail
cd "$(dirname "$0")"

# A sign-in of its own, so another Cloudflare account that wrangler knows on this computer stays signed in
export XDG_CONFIG_HOME="$HOME/.config/cloudstream-relay" WRANGLER_SEND_METRICS=false
mkdir -p "$XDG_CONFIG_HOME"
chmod 700 "$XDG_CONFIG_HOME"

installed="/usr/local/lib/node_modules/wrangler/bin/wrangler.js"
wrangler() {
    if command wrangler --version >/dev/null 2>&1; then command wrangler "$@"
    # Installed for the Intel version of Node, on a Mac with Apple Silicon that has both
    elif [ -x /usr/local/bin/node ] && [ -f "$installed" ]; then /usr/local/bin/node "$installed" "$@"
    else npx wrangler "$@"; fi
}

if ! wrangler whoami 2>/dev/null | grep -q "Account ID"; then
    echo "Your browser opens now. Check there that it shows the account the relay is meant for."
    wrangler login --scopes account:read user:read workers:write workers_scripts:write
fi
wrangler whoami | grep -E "│" || true
read -r -p "Put the relay on this account? [y/N] " answer
case "$answer" in
    y | Y | yes) ;;
    *)
        wrangler logout >/dev/null 2>&1 || true
        echo "Nothing was done. Run this again to sign in with another account."
        exit 1
        ;;
esac

log=$(mktemp)
trap 'rm -f "$log"' EXIT
wrangler deploy | tee "$log"
address=$(grep -oE 'https://[a-z0-9.-]+\.workers\.dev' "$log" | head -1)
[ -n "$address" ] || { echo "It is online, but its address was not found above."; exit 1; }

# Kept here as well, so an update does not need a new one. Cloudflare shows it to nobody again.
file="$XDG_CONFIG_HOME/address"
if [ "${1:-}" = "--new-key" ] || [ ! -s "$file" ] || [ "$(cut -d'#' -f1 "$file")" != "$address/" ]; then
    key=$(openssl rand -hex 20)
    printf '%s' "$key" | wrangler secret put ROOM_KEY >/dev/null
    (umask 077 && printf '%s/#%s' "$address" "$key" > "$file")
fi

echo
echo "The relay is online at $address"
for copy in pbcopy wl-copy "xclip -selection clipboard"; do
    if command -v "${copy%% *}" >/dev/null; then
        $copy < "$file"
        echo "Its address with the key is copied. Paste it in CloudStream: Settings, Watching together, Address of your relay."
        exit 0
    fi
done
echo "Its address with the key is in $file, for CloudStream's Settings, Watching together."
