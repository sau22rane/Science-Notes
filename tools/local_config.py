"""Private, per-machine settings for these tools, read from tools/local.json (kept out of git).

local.example.json shows the shape: the vault folder, the Science Notes notebooks to cut lines from, and the
Samsung Notes folders to read. SCINOTES_VAULT in the environment overrides the vault.
"""
import json, os

_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'local.json')
_CFG = json.load(open(_PATH, encoding='utf-8')) if os.path.exists(_PATH) else {}

VAULT = os.path.expanduser(os.environ.get('SCINOTES_VAULT') or _CFG.get('vault') or '~/Vault')
# (note id, short name, title, pages to use or None for all)
NOTES = [(n['id'], n['short'], n['title'], n.get('pages')) for n in _CFG.get('notes', [])]
# Samsung Notes folder prefix -> short key
SAMSUNG = dict(_CFG.get('samsung', {}))
