"""One-time funding for the single-node test deployment only."""
import json
import os
import subprocess
from http.client import HTTPConnection

# Reuse the original grant identity across upgrades, even if a fresh DB assigns another user ID.
REFERENCE = "testuser-5-perp-usdt-100k-20261223-01"
PRODUCT = "LINEAR_PERPETUAL"
UNITS = 100_000 * 100_000_000


def account():
    env = {f"PG{key}": os.environ[f"POSTGRES_{key}"] for key in ("HOST", "PORT", "USER", "PASSWORD")}
    env.update(PATH=os.environ["PATH"], PGDATABASE=os.environ["POSTGRES_DB"], PGCONNECT_TIMEOUT="5",
               PGOPTIONS="-c default_transaction_read_only=on -c statement_timeout=5000")
    sql = """
        SELECT u.user_id, u.status, a.scale_units,
               EXISTS (SELECT FROM account_balance_adjustments b
                       WHERE b.reference_id = :'ref'
                          OR (b.user_id = u.user_id AND b.product_line = :'product' AND b.asset = 'USDT')),
               EXISTS (SELECT FROM portfolio_cash_flows f
                       WHERE f.user_id = u.user_id AND f.product_line = :'product' AND f.asset = 'USDT')
          FROM gateway_users u CROSS JOIN assets a
         WHERE lower(u.email) = 'testuser@aetern.exchange' AND a.asset = 'USDT';
    """
    result = subprocess.run(
        ["psql", "-XAtqw", "-v", "ON_ERROR_STOP=1", "-v", f"ref={REFERENCE}", "-v", f"product={PRODUCT}"],
        env=env, input=sql, text=True, stdout=subprocess.PIPE, check=True, timeout=12)
    row, = result.stdout.splitlines()
    user, status, scale, adjusted, transferred = row.split("|")
    if status != "NORMAL" or int(user) <= 0 or int(scale) != 100_000_000:
        raise SystemExit("Invalid test account or USDT scale")
    return int(user), adjusted == "t" or transferred == "t"


def seed():
    token = os.environ.get("SURPRISING_GATEWAY_OPERATIONS_TOKEN", "")
    if len(token) < 32 or token != token.strip():
        raise SystemExit("Missing or invalid Gateway operations token")
    user, existing = account()
    if existing:
        print("Test account has prior funding activity. No adjustment sent.")
        return
    body = dict(userId=user, accountType="USDT_PERPETUAL", asset="USDT", amountUnits=UNITS,
                referenceId=REFERENCE, reason="Default single-node test account funding")
    gateway = HTTPConnection("127.0.0.1", 9094, timeout=20)
    try:
        gateway.request("POST", "/internal/v1/operations/liquidity/balance-adjustments",
                        json.dumps(body), {"Content-Type": "application/json", "X-Operations-Token": token})
        response = gateway.getresponse()
        if response.status != 200:
            raise SystemExit(f"Test funding HTTP {response.status}. Check audit for {REFERENCE}.")
        balance = json.load(response)
        if any(balance.get(k) != body[k] for k in ("userId", "accountType", "asset")) or balance.get("equityUnits") != UNITS:
            raise SystemExit(f"Unexpected Core response. Check audit for {REFERENCE}.")
        print(f"Test funding confirmed for user {user}, reference {REFERENCE}")
    finally:
        gateway.close()


if __name__ == "__main__":
    seed()
