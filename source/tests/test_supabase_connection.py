import unittest
from unittest.mock import patch

import httpx

from src.backend.supabase_client import SupabaseManager
from src.utils.config_manager import ConfigManager


class SupabaseConnectionTests(unittest.TestCase):
    url = "https://smartvocabulary.invalid/"
    key = "sb_publishable_test"

    def check_connection(self, handler, url=None, key=None):
        with httpx.Client(transport=httpx.MockTransport(handler)) as client:
            with patch("src.backend.supabase_client.httpx.get", side_effect=client.get):
                return SupabaseManager.test_connection(url or self.url, self.key if key is None else key)

    def test_auth_settings_request_sends_the_supabase_project_key(self):
        def handler(request):
            self.assertEqual(request.method, "GET")
            self.assertEqual(request.url.path, "/auth/v1/settings")
            self.assertEqual(request.headers["apikey"], self.key)
            self.assertNotIn("authorization", request.headers)
            return httpx.Response(200, json={"external": {"email": True}})

        self.assertEqual(self.check_connection(handler), {"success": True})

    def test_rejected_key_is_reported_as_failure(self):
        def handler(request):
            return httpx.Response(401, json={"message": "Invalid API key"})

        result = self.check_connection(handler)
        self.assertFalse(result["success"])
        self.assertIn("API 키", result["error"])
        self.assertNotIn(self.key, result["error"])

    def test_unexpected_success_response_does_not_pass(self):
        for payload in (httpx.Response(200, text="<html>Login</html>"), httpx.Response(200, json={})):
            with self.subTest(payload=payload):
                self.assertFalse(self.check_connection(lambda request: payload)["success"])

    def test_redirect_does_not_forward_key(self):
        visited = []

        def handler(request):
            visited.append(request.url.host)
            return httpx.Response(302, headers={"location": "https://other.invalid/auth/v1/settings"})

        self.assertFalse(self.check_connection(handler)["success"])
        self.assertEqual(visited, ["smartvocabulary.invalid"])

    def test_timeout_and_network_failure_are_reported(self):
        for error, expected in ((httpx.ReadTimeout, "시간"), (httpx.ConnectError, "연결")):
            with self.subTest(error=error):
                def handler(request):
                    raise error("request failed", request=request)

                result = self.check_connection(handler)
                self.assertFalse(result["success"])
                self.assertIn(expected, result["error"])

    def test_invalid_inputs_do_not_send_an_http_request(self):
        def handler(request):
            self.fail("Invalid input must be rejected before making a request")

        self.assertFalse(self.check_connection(handler, url="http://smartvocabulary.invalid")["success"])
        self.assertFalse(self.check_connection(handler, key="")["success"])

    def test_failed_config_write_keeps_the_current_client_and_settings(self):
        manager = object.__new__(SupabaseManager)
        previous_client = object()
        manager.client = previous_client
        previous_config = {"supabase_url": "https://old.invalid", "supabase_key": "old-key"}
        with (
            patch.object(ConfigManager, "_config_cache", previous_config),
            patch.object(ConfigManager, "sync", return_value=False),
        ):
            self.assertFalse(manager.update_config(self.url, self.key))
            self.assertIs(manager.client, previous_client)
            self.assertEqual(ConfigManager.get_supabase_config(), ("https://old.invalid", "old-key"))
