#!/usr/bin/env bash
# Run only on the single-node test host, before starting Gateway.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
config=/etc/surprising/linear-perpetual.env
if [[ ! -e "$config" ]]; then
    install -m 0600 linear-perpetual.env.example "$config"
fi
chmod 0600 "$config"
if ! grep -q '^SURPRISING_GATEWAY_OPERATIONS_TOKEN=' "$config"; then
    python3 -c 'import secrets; print("\nSURPRISING_GATEWAY_OPERATIONS_TOKEN=" + secrets.token_hex(32))' >> "$config"
fi
if ! awk -F= '/^SURPRISING_GATEWAY_OPERATIONS_TOKEN=/{n++; valid=length($2)>=32} END{exit !(n==1 && valid)}' "$config"; then
    echo "Expected one Gateway operations token of at least 32 characters" >&2
    exit 1
fi
install -m 0644 surprising-test-funds.service /etc/systemd/system/
systemctl daemon-reload
systemctl enable surprising-test-funds.service
