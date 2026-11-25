import importlib.util
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('start_app', Path(__file__).parents[1] / 'scripts' / 'start_app.py')
app = importlib.util.module_from_spec(spec)
spec.loader.exec_module(app)


class ConfigurationTest(unittest.TestCase):
    def test_deepseek_profile_and_no_credential_leak_on_override(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / 'profile'
            p.write_text('DEEPSEEK_BASE_URL=https://api.deepseek.com\nDEEPSEEK_MODEL=deepseek-flash\nDEEPSEEK_API_KEY=secret\n')
            local = {'ASPEN_AI_PROFILE_FILE': str(p)}
            configured = app.resolve_environment({}, local)
            self.assertEqual(configured['ASPEN_AI_ENDPOINT'], 'https://api.deepseek.com/chat/completions')
            self.assertEqual(configured['ASPEN_AI_API_KEY'], 'secret')
            overridden = app.resolve_environment({'ASPEN_AI_ENDPOINT':'https://example.org/chat','ASPEN_AI_MODEL':'other'}, local)
            self.assertNotIn('ASPEN_AI_API_KEY', overridden)

    def test_generic_profile_key_is_bound_to_its_endpoint(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / 'profile'
            p.write_text('ASPEN_AI_ENDPOINT=https://one.example/chat\nASPEN_AI_MODEL=one\nASPEN_AI_API_KEY=secret\n')
            local = {'ASPEN_AI_PROFILE_FILE': str(p)}
            self.assertEqual(app.resolve_environment({},local)['ASPEN_AI_API_KEY'], 'secret')
            self.assertNotIn('ASPEN_AI_API_KEY',app.resolve_environment({'ASPEN_AI_ENDPOINT':'https://two.example/chat'},local))

    def test_explicit_no_ai_removes_inherited_config(self):
        source = {'ASPEN_AI_PROFILE_FILE': '/missing', 'ASPEN_AI_ENDPOINT': 'https://example.org',
                  'ASPEN_AI_MODEL': 'x', 'ASPEN_AI_API_KEY': 'secret', 'PATH': '/bin'}
        self.assertEqual(app.without_ai(source), {'PATH': '/bin'})
        self.assertIn('ASPEN_AI_API_KEY', source)

    def test_reject_unsafe_url(self):
        for url in ('http://example.com/chat', 'https://user:pass@example.com/chat', 'https://example.com/chat?key=secret'):
            with self.assertRaises(ValueError): app.resolve_environment({'ASPEN_AI_ENDPOINT':url,'ASPEN_AI_MODEL':'m'}, {})

if __name__ == '__main__': unittest.main()
