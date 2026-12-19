"""在 server/account 下运行 python -m unittest -v test_database。"""

import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from datetime import timedelta


SERVER = Path(__file__).resolve().parents[1]


def services(project, port):
    # 单独渲染副本，避免 Compose 自动加载部署目录的 .env 和覆盖文件。
    with tempfile.TemporaryDirectory() as directory:
        source = SERVER / project / 'docker-compose.yml'
        compose = ['docker-compose'] if shutil.which('docker-compose') else ['docker', 'compose']
        result = subprocess.check_output(
            [*compose, '-p', project, '-f', '-', 'config', '--format', 'json'],
            input=source.read_bytes(), cwd=directory,
            env={'PATH': os.environ['PATH'], 'HOME': directory, 'POSTGRES_PASSWORD': 'test-only',
                 'ADMIN_USER': 'test', 'ADMIN_PASSWORD': 'test', 'SECRET': 'test',
                 'PUBLIC_BASE': 'https://example.test', 'PARSE_APP_ID': 'test',
                 'PARSE_CLIENT_KEY': 'test', **port},
        )
    return json.loads(result)['services']


class DatabaseTest(unittest.TestCase):
    def test_loopback(self):
        for env, expected in [({}, '5432'), ({'ACCOUNT_DB_PORT': '15432'}, '15432')]:
            with self.subTest(port=expected):
                account = services('account', env)
                web = services('admin', env)['web']
                self.assertEqual(web['network_mode'], 'host')
                url = 'postgresql://aii:test-only@'
                self.assertEqual(web['environment']['DATABASE_URL'], url + f'127.0.0.1:{expected}/aii')
                self.assertEqual(account['api']['environment']['DATABASE_URL'], url + 'db:5432/aii')
                ports = account['db'].get('ports', [])
                self.assertEqual(len(ports), 1)
                self.assertEqual((ports[0]['host_ip'], str(ports[0]['published']), ports[0]['target']),
                                 ('127.0.0.1', expected, 5432))

    @unittest.skipUnless(os.getenv('TEST_PG_PORT'), '指定临时 PostgreSQL 的 TEST_PG_PORT')
    def test_issue_session(self):
        from api import main

        with main.psycopg.connect(host='127.0.0.1', port=int(os.environ['TEST_PG_PORT']),
                                  user='aii', dbname='aii', password='test-only') as conn:
            conn.execute("set local time zone 'UTC'")
            conn.execute('create temp table sessions (token text primary key, user_id text, expires_at timestamptz)')
            token = main.issue_session(conn, 'test-user')
            row = conn.execute('select user_id, expires_at - now() from sessions where token = %s',
                               (token,)).fetchone()
            self.assertEqual(row, ('test-user', timedelta(days=main.SESSION_DAYS)))
