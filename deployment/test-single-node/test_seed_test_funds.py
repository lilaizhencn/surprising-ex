import io
import json
import os
import unittest
from unittest.mock import patch

import seed_test_funds as funds


@patch.dict(os.environ, SURPRISING_GATEWAY_OPERATIONS_TOKEN="x" * 64)
class FundingTest(unittest.TestCase):
    @patch.object(funds, "HTTPConnection")
    def test_existing_account_never_replenished(self, http):
        with patch.object(funds, "account", return_value=(5, True)):
            funds.seed()
        http.assert_not_called()

    @patch.object(funds, "HTTPConnection")
    def test_new_account_uses_real_id_and_original_reference(self, http):
        response = io.BytesIO(b'{"userId":4,"asset":"USDT","accountType":"USDT_PERPETUAL","equityUnits":10000000000000}')
        response.status = 200
        gateway = http.return_value
        gateway.getresponse.return_value = response
        with patch.object(funds, "account", return_value=(4, False)):
            funds.seed()
        http.assert_called_once_with("127.0.0.1", 9094, timeout=20)
        gateway.request.assert_called_once()
        method, path, body, headers = gateway.request.call_args.args
        self.assertEqual((method, path), ("POST", "/internal/v1/operations/liquidity/balance-adjustments"))
        self.assertEqual(headers["X-Operations-Token"], "x" * 64)
        request = json.loads(body)
        self.assertEqual(request["userId"], 4)
        self.assertEqual(request["referenceId"], "testuser-5-perp-usdt-100k-20261223-01")
        self.assertEqual(request["amountUnits"], 10_000_000_000_000)

    @patch.object(funds, "HTTPConnection")
    def test_unknown_result_is_not_retried(self, http):
        gateway = http.return_value
        gateway.getresponse.side_effect = TimeoutError
        with patch.object(funds, "account", return_value=(5, False)), self.assertRaises(TimeoutError):
            funds.seed()
        gateway.request.assert_called_once()
        gateway.close.assert_called_once()

    @patch.object(funds, "HTTPConnection")
    def test_missing_token_fails_closed(self, http):
        with patch.dict(os.environ, SURPRISING_GATEWAY_OPERATIONS_TOKEN=""), self.assertRaises(SystemExit):
            funds.seed()
        http.assert_not_called()
