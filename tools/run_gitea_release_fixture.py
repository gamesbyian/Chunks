"""Run the two live public-release journeys on an isolated, disposable Gitea."""
import base64
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

IMAGE = 'gitea/gitea:1.25.4@sha256:17d18218be2dad1f8ed402a4f906989505c90ab8b66ee9befcecfb5d470133e7'
REQUIRED = {
    'GiteaReleaseInteropTest': 'publisherAndRecipientAgreeOnLiveReleaseThenDetectEditAndWithdrawal',
    'PublicReleasePublisherTest': 'liveGiteaPublishReviseWithdraw',
}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def provision(container):
    http = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    base = 'http://127.0.0.1:3300/api/v1'
    for _ in range(60):
        try:
            with http.open(base + '/version', timeout=2) as reply:
                if json.load(reply)['version'] != '1.25.4':
                    raise RuntimeError('Unexpected Gitea version')
                break
        except (urllib.error.URLError, OSError):
            time.sleep(1)
    else:
        raise RuntimeError('Disposable Gitea did not start')

    env = {}
    for login, repo, key in [('publisher', 'shares', 'CHUNKS_GITEA_PUBLISH_TOKEN'),
                             ('otherfixture', 'share', 'CHUNKS_GITEA_OTHER_TOKEN'),
                             ('chunksfixture', 'share', 'CHUNKS_GITEA_FIXTURE_PASSWORD')]:
        password = secrets.token_hex(24)
        created = subprocess.run(['docker', 'exec', '-u', 'git', container, 'gitea', 'admin', 'user', 'create',
                                  '--username', login, '--password', password, '--email', login + '@example.test',
                                  '--must-change-password=false'], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if created.returncode:
            raise RuntimeError('Cannot create fixture user ' + login)
        auth = base64.b64encode(f'{login}:{password}'.encode()).decode()

        def post(path, data):
            request = urllib.request.Request(base + path, json.dumps(data).encode(),
                                             {'Authorization': 'Basic ' + auth, 'Content-Type': 'application/json'})
            with http.open(request, timeout=15) as reply:
                if reply.status != 201:
                    raise RuntimeError('Fixture initialization refused')
                return json.load(reply)

        if repo:
            post('/user/repos', dict(name=repo, auto_init=True, private=False))
        env[key] = password if login == 'chunksfixture' else post('/users/' + login + '/tokens',
            dict(name='test', scopes=['write:repository', 'read:user']))['sha1']
    return env


def require_live_results():
    folder = Path('app/build/test-results/testDebugUnitTest')
    for suite, name in REQUIRED.items():
        report = ET.parse(folder / f'TEST-io.github.gamesbyian.chunks.create.{suite}.xml')
        cases = [c for c in report.iter('testcase') if c.get('name') == name]
        if len(cases) != 1 or any(cases[0].find(tag) is not None for tag in ('skipped', 'failure', 'error')):
            raise RuntimeError('Required Gitea journey did not pass: ' + name)
        print('Confirmed disposable Gitea journey', name)


if __name__ == '__main__':
    container = subprocess.check_output(['docker', 'run', '-d', '--rm', '-p', '127.0.0.1:3300:3000',
        '-e', 'GITEA__security__INSTALL_LOCK=true', '-e', 'GITEA__server__ROOT_URL=https://git.example.test/',
        '-e', 'GITEA__server__DISABLE_SSH=true', '-e', 'GITEA__service__DISABLE_REGISTRATION=true',
        '-e', 'GITEA__database__DB_TYPE=sqlite3', IMAGE], text=True).strip()
    try:
        environment = provision(container)
        if sys.argv[1:] == ['--check-fixture']:
            print('Gitea fixture ready with three repositories and three accounts')
        else:
            subprocess.run(sys.argv[1:], env={**os.environ, **environment}, check=True)
            require_live_results()
    finally:
        subprocess.run(['docker', 'rm', '-f', container], check=True, stdout=subprocess.DEVNULL)
