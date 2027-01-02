"""Run the unmodified Dagsverk distribution against a private synthetic cloud inside a network namespace."""

import argparse
import asyncio
import base64
from contextlib import contextmanager
import hashlib
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import pwd
import secrets
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import time
from zipfile import ZipFile

from cloud_rig import (PYTHON, ROOT, SOCKET, check_secrets, distribution_digest, forward, namespace,
                       private, verify_upgrade)


API = '/api/v1/remarkable'
LOCAL = ('127.0.0.1', 8080)
HOSTS = ('webapp-prod.cloud.remarkable.engineering', 'eu.tectonic.remarkable.com')
PANEL = Path('/web/check_panel.mjs')
INSTANCE_PANEL = Path('/web/instance_panel.mjs')
RESTART = Path('/probes/restart.sock')
WORKER = Path('/worker')
PREVIOUS = Path('/previous.zip')
POSTGRES = Path(__file__).resolve() == Path('/probes/check_application.py') and Path('/postgres_rig.py').is_file()


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def disposable(home, directory, endpoint):
    # Never give the worker access to the installed service, even if the operator passes a fixture path.
    require(home.parent == Path('/tmp') and home.name.startswith('dv-rig-')
            and home != Path(pwd.getpwuid(os.getuid()).pw_dir) and home.resolve() == home
            and directory.resolve() == home / 'desktop'
            and endpoint.resolve() == home / '.local/share/dagsverk-rmfakecloud/run/cloud.sock',
            'Desktop round trips require the temporary library created by check_rig.py')
    private(home)


def fixture_tls():
    # Generated inside the private namespace and tmpfs. No host DNS, key or trust-store changes.
    Path('hosts').write_text('127.0.0.1 localhost\n192.0.2.1 ' + ' '.join(HOSTS) + '\n')
    subprocess.run(['openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
                    '-config', '/dev/null', '-subj', '/CN=fixture.invalid', '-keyout', 'fixture.key',
                    '-addext', 'subjectAltName=IP:127.0.0.1,' + ','.join('DNS:' + host for host in HOSTS),
                    '-out', 'fixture.pem'], check=True, stderr=subprocess.DEVNULL)
    subprocess.run(['keytool', '-importcert', '-noprompt', '-alias', 'fixture', '-file', 'fixture.pem',
                    '-storepass', 'changeit', '-keystore', 'fixture.p12'], check=True)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain('fixture.pem', 'fixture.key')
    return tls


@contextmanager
def server(key=None, *, destination=False, previous=False):
    env = dict(os.environ, DAGSVERK_SERVER_DB_URL='jdbc:h2:/tmp/test', DAGSVERK_SERVER_TOKENS_FILE='/tmp/tokens.json',
               DAGSVERK_SERVER_SETUP_FILE='/tmp/setup.json' if Path('setup.json').exists() else 'NONE',
               TIMEKEEPER_CONNECT_SHARED='false',
               TIMEKEEPER_PUBLIC_ORIGIN='https://127.0.0.1:8443' if PANEL.exists() else 'NONE')
    if key is None:
        env.pop('DAGSVERK_REMARKABLE_DEVICE_KEY', None)
    else:
        env['DAGSVERK_REMARKABLE_DEVICE_KEY'] = key
    package = Path('previous' if previous else '.') / 'timekeeper-server'
    command = ['java', '-XX:ActiveProcessorCount=2', '-XX:TieredStopAtLevel=1', '-Xmx768m',
               '-DsocksProxyHost=127.0.0.1', '-DsocksProxyPort=1080',
               '-Djdk.net.hosts.file=/tmp/hosts', '-Djavax.net.ssl.trustStore=/tmp/fixture.p12',
               '-Djavax.net.ssl.trustStorePassword=changeit', '-Dquarkus.http.host=127.0.0.1',
               '-Dquarkus.http.port=8080', '-jar', package / 'quarkus-run.jar']
    if INSTANCE_PANEL.is_file():
        require(WORKER.is_dir(), 'Instance recovery needs an isolated worker')
        storage = '/tmp/destination-backups' if destination else '/tmp/source-backups'
        command.insert(1, '-Dtimekeeper.instance-backup.storage=' + storage)
        env.update(DAGSVERK_PACKAGE_ID='dagsverk')
    if destination:
        require(INSTANCE_PANEL.is_file(), 'Missing isolated recovery fixture')
        env.update(DAGSVERK_SERVER_DB_URL='jdbc:h2:/tmp/destination', DAGSVERK_SERVER_TOKENS_FILE='NONE',
                   DAGSVERK_SERVER_SETUP_FILE='/tmp/destination-setup.json',
                   DAGSVERK_INSTANCE_RESTORE_STORAGE='/tmp/destination-restore')
    if POSTGRES:
        secret = '/tmp/destination-secret' if destination else '/tmp/secret'
        require(WORKER.is_dir() and Path(secret).is_file(), 'Missing isolated PostgreSQL fixture')
        # The recovery helper supplies an explicit JDBC password before Quarkus starts.
        port = 5433 if destination else 5432
        env.update(DAGSVERK_SERVER_DB_URL=f'jdbc:postgresql://127.0.0.1:{port}/postgres',
                   DAGSVERK_SERVER_DB_USER='fixture', DAGSVERK_SERVER_DB_PASSWORD_FILE=secret)
        command[1:1] = ['-Duser.home=/tmp', '-Dquarkus.profile=postgresql']
    with subprocess.Popen(command, env=env, stdin=subprocess.DEVNULL,
                          stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT) as process:
        try:
            deadline = time.monotonic() + 90
            while time.monotonic() < deadline:
                require(process.poll() is None, 'Check the PostgreSQL-profile distribution and database startup'
                        if POSTGRES else 'Packaged server exited during startup')
                conn = HTTPConnection(*LOCAL, timeout=3)
                try:
                    conn.request('GET', '/q/health/ready')
                    if conn.getresponse().status == 200:
                        break
                except OSError:
                    pass
                finally:
                    conn.close()
                time.sleep(0.2)
            else:
                raise SystemExit('Packaged server took too long to start')
            yield
        finally:
            process.terminate()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()


def code():
    conn = HTTPConnection('localhost', timeout=12)
    conn.sock = socket.socket(socket.AF_UNIX)
    conn.sock.settimeout(12)
    conn.sock.connect('/cloud.sock')
    try:
        conn.request('POST', '/ui/api/login', Path('/login.json').read_bytes(), {'Content-Type':'application/json'})
        response = conn.getresponse()
        require(response.status == 200, 'Synthetic login failed')
        response.read()
        cookie = response.getheader('Set-Cookie').split(';', 1)[0]
        conn.request('GET', '/ui/api/newcode', headers={'Cookie':cookie})
        response = conn.getresponse()
        require(response.status == 200, 'Test code unavailable')
        return json.loads(response.read())
    finally:
        conn.close()


def webdav_change(tokens):
    """Edit the second line of a note whose first line has changed on the disconnected peer."""
    def request(method, expected, role='writer', body=None, tag=None):
        credential = base64.b64encode(('vault:' + tokens[role]).encode()).decode()
        headers = {'Authorization': 'Basic ' + credential}
        if tag:
            headers.update({'If-Match': tag, 'Content-Type': 'text/markdown'})
        conn = HTTPConnection(*LOCAL, timeout=30)
        try:
            conn.request(method, '/dav/notes/Studio/Workshop.md', body, headers)
            response = conn.getresponse()
            require(response.status == expected, f'WebDAV {method} expected {expected}, got {response.status}')
            return response.read(), response.getheader('ETag')
        finally:
            conn.close()

    source, tag = request('GET', 200)
    require(source == b'# Test note\nPlan\n' and tag, 'Expected the original workshop note and its validator')
    updated = b'# Test note\nShared plan\n'
    request('PUT', 403, 'reader', updated, tag)
    request('PUT', 204, body=updated, tag=tag)
    request('PUT', 412, body=source, tag=tag)
    saved, current = request('GET', 200)
    require(saved == updated and current and current != tag, 'Unexpected content after stale WebDAV write')
    print('PASS conditional WebDAV edit, read-only denial and stale retry while the peer change is pending', flush=True)


def exercise():
    registry = []
    tokens = {}
    for role, owner in [('writer', 'owner-a'), ('reader', 'owner-a'), ('other', 'owner-b'),
                        ('member', 'owner-c'), ('member-reader', 'owner-c'), ('recovered', 'owner-d')]:
        tokens[role] = secrets.token_urlsafe(32)
        registry.append(dict(ownerId=owner, sha256=hashlib.sha256(tokens[role].encode()).hexdigest(),
                             permissions=['read'] if role in ('reader', 'member-reader') else ['read', 'write']))
    Path('tokens.json').write_text(json.dumps(registry))
    password = secrets.token_urlsafe(32)
    passphrase = secrets.token_urlsafe(32)
    preserved = None

    def desktop(role='writer', **fields):
        result = subprocess.run(['/node', PANEL], input=json.dumps(dict(token=tokens[role], **fields)).encode(),
                                timeout=240, env=dict(os.environ, TZ='UTC'))
        require(result.returncode == 0, 'Desktop fixture did not complete')

    def call(method='GET', path=API, *, tag=None, role='writer', body=None, status=200):
        headers = {'Authorization':'Bearer ' + tokens[role]}
        if tag:
            headers['If-Match'] = tag
        if body is not None:
            headers['Content-Type'] = 'application/json'
            body = json.dumps(body).encode()
        conn = HTTPConnection(*LOCAL, timeout=45)
        try:
            conn.request(method, path, body, headers)
            response = conn.getresponse()
            payload = response.read()
            require(response.status == status, f'{method} {path} expected {status}, got {response.status}')
            require(response.getheader('Cache-Control') == 'no-store', 'Expected private responses')
            return json.loads(payload), response.getheader('ETag')
        finally:
            conn.close()

    def pair(tag):
        once = code()
        state, tag = call('POST', API + '/pair', tag=tag, body=dict(code=once))
        require(state['paired'] and state['lastCheck'] is None, 'Pairing should not read the library')
        call('POST', API + '/pair', tag=tag, body=dict(code=once), status=422)
        state, tag = call()
        require(state['paired'] and not state['reconnect'], 'Rejected code replaced a working connection')
        return tag

    def scan(tag):
        state, tag = call('POST', API + '/check', tag=tag)
        require(state['lastCheck'] and state['itemCount'] == 2 and state['schemaVersion'] == 3
                and state['automaticWrites'], 'Expected the seeded library and automatic sync capability')
        return tag

    def worker(stage, device_key=None, *, decision=None):
        # The independent peer and recovery probes share only the disposable application database.
        if device_key is None and stage not in ('automatic-before', 'automatic-legacy', 'automatic-manual'):
            # Read only the throwaway installation's wrapping key inside this private namespace.
            device_key = base64.b64encode(Path('/tmp/account-archives/.remarkable/device.key').read_bytes()).decode()
        command = ['java', '-XX:ActiveProcessorCount=2', '-Xmx512m', '-Djava.awt.headless=true']
        if POSTGRES:
            command.extend(['-Duser.home=/tmp', '-Ddagsverk.rig.postgres=true'])
        command.extend(['-cp', '/worker:/worker/*', 'net.resheim.timekeeper.server.DesktopWorkerProbe', stage])
        payload = dict(key=device_key, code=code(), decision=decision)
        result = subprocess.run(command, input=json.dumps(payload).encode(), timeout=150)
        require(result.returncode == 0, 'Desktop worker did not complete')

    def automatic_sync():
        worker('automatic-before')
        if PREVIOUS.is_file():
            with server(previous=True):
                desktop(role='member', setup=setup, password=password, automatic='legacy', code=code())
                previous, _ = call(path=API + '/sync', role='member')
                automatic = previous.get('automaticWrites', False)
            # Until the new server starts, inspect only the peer library. Never open the old database here.
            worker('automatic-legacy')
            with server():
                if not automatic:
                    status, _ = call(path=API + '/sync', role='member')
                    require(not status['automaticWrites'] and status['canRequest']
                            and status['phase'] == 'QUEUED' and status['queued'] == 1,
                            'Expected one pending manual upgrade')
                    worker('automatic-manual')
                desktop(role='member', automatic='repair', alreadyAutomatic=automatic)
        else:
            with server():
                desktop(role='member', automatic='send', code=code())
        worker('automatic-sent')
        with server():
            desktop(role='member', automatic='receive')
        worker('automatic-received')
        with server():
            desktop(role='member', automatic='update')
        worker('automatic-updated')
        if not PREVIOUS.is_file():
            with server():
                desktop(role='member', automatic='extend')
            worker('automatic-extended')
            for decision in ('local', 'cloud', 'spelling', 'merge'):
                with server():
                    desktop(role='member', automatic='trip-pause', decision=decision)
                worker('trip-peer', decision=decision)
                with server():
                    desktop(role='member', automatic='trip-review', decision=decision)
                    if decision != 'merge':
                        worker('trip-chosen', decision=decision)
                        continue
                    # Keep the scheduler alive between the accepted merge and the trash event.
                    worker('trip-trash')
                    worker('trip-restored')
                    desktop(role='member', automatic='trip-restored')
            with server():
                desktop(role='member', automatic='trail')
            worker('trail-sent')
            with server():
                desktop(role='member', automatic='trail-returned')
            worker('trail-received')
            with server():
                desktop(role='member', automatic='diagrams')
            worker('diagrams-sent')
            with server():
                from account_rig import roundtrip
                desktop(role='member', automatic='diagrams-returned')
                roundtrip(tokens['member-reader'], tokens['member'], tokens['recovered'], diagrams=True)
            with server():
                require(not call(role='recovered')[0]['paired'], 'Diagram restore installed a cloud session')
                call(path=API + '/selection', role='recovered', status=409)
                desktop(role='recovered', restoredDiagrams=True)
                call(path=API + '/selection', role='recovered', status=409)
            worker('diagrams-held')
            if Path('/desktop-fixture/inline.rmdoc').is_file():
                with server():
                    receive_guide()
                worker('inline-received')
            detached = Path('/desktop-fixture/inline-detached.rmdoc').is_file()
            if detached:
                worker('inline-detach')
            with server():
                if detached:
                    # A decision wakes the scheduler. Keep its server alive through the following sync.
                    desktop(role='member', inline='detached')
                    worker('inline-accepted')
                desktop(role='member', automatic='diagrams-resolve')
                request_one_note()
                worker('diagrams-resolved')
                desktop(role='member', automatic='trip-shifted')
            worker('trip-shifted')

    def request_one_note():
        # Keep the same multi-note scope. A focused check must leave the full manual pass due.
        note, outside = json.loads(Path('/tmp/automatic-notes.json').read_bytes())
        rules, tag = call(path=selection, role='member')
        call('PUT', selection, tag=tag, role='member', body=dict(included=rules['included'], excluded=rules['excluded'],
                                                               paused=False, automatic=False))
        status, tag = call(path=API + '/sync', role='member')
        require(status['canRequest'] and not status['automaticWrites'], 'Expected an idle manual selection')
        focus = API + '/sync?entryId='
        call('POST', focus, tag=tag, role='member', status=400)
        call('POST', focus + note + '&entryId=' + note, tag=tag, role='member', status=400)
        call('POST', focus + note, tag=tag, role='member-reader', status=403)
        call('POST', focus + outside, tag=tag, role='member', status=409)
        desktop(role='member', automatic='note-now')
        status, fresh = call(path=API + '/sync', role='member')
        require(status['selectionRevision'] == call(path=selection, role='member')[0]['selectionRevision']
                and tag != fresh and status['canRequest'] and status['phase'] == 'QUEUED'
                and not status['automaticWrites'] and not status['problem'], 'Expected only the note to be checked')
        call('POST', focus + note, tag=tag, role='member', status=412)

    def receive_guide():
        from account_rig import request
        # Publish a selected folder without resolving the unrelated Coast route review.
        folder, _ = request(tokens['member'], 'POST', '/api/v1/notes/folders', dict(path='Landing'), status=201)
        rules, tag = call(path=selection, role='member')
        call('PUT', selection, tag=tag, role='member', body=dict(included=rules['included'] + [json.loads(folder)['id']],
                                                               excluded=rules['excluded'], paused=False, automatic=True))
        deadline = time.monotonic() + 60
        while True:
            status, _ = call(path=API + '/sync', role='member')
            # Changing scope clears lastSuccess. Coast route still needs review after the folder is sent.
            if (status['phase'] == 'ATTENTION' and status['review'] == 1 and not status['queued']
                    and not status['blocked'] and status['automaticWrites']):
                break
            require(time.monotonic() < deadline, 'Did not publish the selected Landing folder')
            time.sleep(1)
        worker('inline-send')
        desktop(role='member', inline=True)

    def review_layout():
        nonlocal preserved
        from account_rig import roundtrip
        # The peer deliberately lost a successful creation receipt. A fast restore can finish
        # before the retry window closes, especially when the PostgreSQL server stays up.
        status, _ = call(path=API + '/sync')
        require(not status['automaticWrites'] and status['review'] == 1
                and status['issues'][0]['reason'] == 'LAYOUT' and status['issues'][0]['comparison'],
                'Expected the held layout beside the uncertain write')
        held = status['issues']
        deadline = time.monotonic() + 30
        waiting = status['phase'] == 'RETRYING'
        while status['phase'] == 'RETRYING':
            require(status['problem'] == 'UNCERTAIN' and status['retryAt'] and not status['canRequest']
                    and status['issues'] == held, 'Lost the held layout or the retry fence')
            require(time.monotonic() < deadline, 'Uncertain write did not leave the initial retry window')
            time.sleep(0.5)
            status, _ = call(path=API + '/sync')
        require(status['phase'] == 'ATTENTION' and status['canRequest'] and status['issues'] == held,
                'Expected a manual review after the retry window')
        if waiting:
            print('PASS retry window closed with the same layout still available for manual review', flush=True)
        if INSTANCE_PANEL.is_file():
            desktop(instance='backup', password=password, passphrase=passphrase)
        preserved = roundtrip(tokens['reader'], tokens['writer'], tokens['other'])
        require(not call(role='other')[0]['paired'], 'Account import installed a cloud session')
        call(path=API + '/selection', role='other', status=409)
        desktop(role='other', restored=True)
        status, _ = call(path=API + '/sync')
        require(status['phase'] == 'ATTENTION' and status['canRequest'] and status['issues'] == held,
                'Expected a held image and an idle manual worker')
        review = API + '/reviews/' + status['issues'][0]['entryId']
        comparison, tag = call(path=review, role='reader')
        require(comparison['online'] and not comparison['updated'], 'Expected a fresh comparison')
        call('PUT', review, tag=tag, role='reader', body=dict(choice='BOTH'), status=403)
        desktop(reopen=True)
        status, _ = call(path=API + '/sync')
        require(status['canRequest'] and not status['review'], 'Unexpected transfer or pending conflict')
        call(path=review, status=404)

    selection = API + '/selection'
    if PANEL.exists():
        from configure_accounts import create_challenge
        setup, _ = create_challenge(Path('setup.json'), owner='owner-a')
    if PREVIOUS.is_file():
        return automatic_sync()
    with server():
        if PANEL.exists():
            desktop(setup=setup, password=password, code=code(), checklist=WORKER.is_dir())
        member, tag = call(role='member')
        require(member['available'] and not member['paired'], 'Regular account cannot pair by default')
        member, _ = call('POST', API + '/pair', role='member', tag=tag, body=dict(code=code()))
        require(member['paired'], 'Regular account pairing failed')
        state, before = call()
        require(state['available'] and not state['paired'], 'Unexpected initial state')
        tag = scan(pair(before))
        require(not call(role='other')[0]['paired'], 'Connection crossed accounts')
        call('POST', API + '/check', tag=tag, role='reader', status=403)
        scope, validator = call(path=selection)
        saved = {field:scope[field] for field in ('included', 'excluded', 'paused')}
        folder = next(item['id'] for item in scope['items'] if item['kind'] == 'FOLDER')
        rules = dict(included=[folder], excluded=[], paused=True)
        call('PUT', selection, tag=validator, body=rules)
        call('PUT', selection, tag=validator, body=rules, status=412)
        progress, validator = call(path=API + '/sync')
        require(progress['phase'] == 'PAUSED' and not progress['canRequest'], 'Paused selection became active')
        call('POST', API + '/sync', tag=validator, role='reader', status=403)
        call('POST', API + '/sync', tag=validator, status=409)
        print('PASS packaged pairing, rejected replay, index, access control and guarded selection', flush=True)
    with server():
        member, tag = call(role='member')
        require(member['paired'] and not member['reconnect'], 'Regular account lost pairing on restart')
        member, tag = call('POST', API + '/check', role='member', tag=tag)
        require(member['lastCheck'] and member['itemCount'] == 2, 'Regular account could not check the library')
        call('DELETE', role='member', tag=tag)
        print('PASS non-admin pairing and restart without a configured key, isolated disconnect', flush=True)
        state, tag = call()
        require(state['paired'] and not state['reconnect'], 'Encrypted device did not survive restart')
        tag = scan(tag)
        state, old = call(path=selection)
        require(state['included'] == [folder] and state['paused'], 'Lost selection on restart')
        if RESTART.is_socket():
            # Only check_rig.py owns this listener. No key or account information crosses it.
            with socket.socket(socket.AF_UNIX) as control:
                control.settimeout(45)
                control.connect(str(RESTART))
                require(control.recv(1) == b'1', 'Temporary provider restart failed')
            call('POST', API + '/check', tag=tag, status=409)
            rejected, current = call()
            require(rejected['paired'] and rejected['reconnect'] and rejected['problem'] == 'RECONNECT'
                    and not rejected['automaticWrites'], 'Expected rejection of the old device credential')
            call('POST', API + '/check', tag=tag, status=412)
            call('POST', API + '/check', tag=current, status=409)
            if PANEL.exists():
                desktop(reconnect=True, code=code())
            else:
                scan(pair(current))
            renewed, tag = call()
            require(renewed['paired'] and not renewed['reconnect'] and renewed['lastCheck']
                    and renewed['itemCount'] == 2 and renewed['automaticWrites'], 'Fresh pairing failed')
            restored, _ = call(path=selection)
            require(restored['included'] == [folder] and restored['paused'], 'Re-pairing changed the selection')
            require(not call(role='other')[0]['paired'], 'Re-pairing crossed accounts')
            print('PASS provider key rotation, rejected device, stale request and fresh pairing with selection paused',
                  flush=True)
        state, tag = call('DELETE', tag=tag)
        require(not state['paired'], 'Local disconnect failed')
        call(path=selection, status=409)
        tag = scan(pair(tag))
        call('PUT', selection, tag=old, body=rules, status=412)
        restored, validator = call(path=selection)
        require(restored['included'] == [folder], 'Same-account selection was lost')
        if WORKER.is_dir():
            require(len(saved['included']) == len(saved['excluded']) == 1 and not saved['paused'],
                    'Expected a folder and exclusion from Desktop')
            call('PUT', selection, tag=validator, body=saved)
            if POSTGRES:
                worker('publish')
                require(call()[0]['paired'], 'Lost pairing during the first worker pass')
        print('PASS Dagsverk restart, device reuse, local disconnect, re-pair and stale selection fence', flush=True)

    if WORKER.is_dir():
        if not POSTGRES:
            worker('publish')
        with server():
            webdav_change(tokens)
            desktop(complete=True)
            if POSTGRES:
                worker('reconcile')
                review_layout()
                print('PASS Desktop, WebDAV, worker and review on one running PostgreSQL application', flush=True)
        if not POSTGRES:
            worker('reconcile')
            with server():
                review_layout()
    with server(base64.b64encode(secrets.token_bytes(32)).decode()):
        state, tag = call()
        require(state['reconnect'], 'Changed device key was not detected')
        call('POST', API + '/check', tag=tag, status=409)
        call('DELETE', tag=tag)
        print('PASS unavailable credential requires reconnect and permits local disconnect', flush=True)

    if INSTANCE_PANEL.is_file():
        from account_rig import export, files
        fresh = base64.b64encode(secrets.token_bytes(32)).decode()
        challenge, _ = create_challenge(Path('destination-setup.json'), owner='bootstrap')
        with server(fresh, destination=True):
            desktop(instance='restore', setup=challenge, password=secrets.token_urlsafe(32), passphrase=passphrase)
        with server(fresh, destination=True):
            state, tag = call()
            require(not state['paired'] and not state['reconnect'], 'Restore retained a device credential')
            require(files(export(tokens['writer'])) == preserved, 'Instance recovery changed native evidence')
            call(path=selection, status=409)
            pair(tag)
            scope, _ = call(path=selection)
            require(scope['paused'] and all(scope[name] == saved[name] for name in ('included', 'excluded')),
                    'Recovered selection should be paused with the original rules')
            require(call(path=API + '/sync')[0]['phase'] == 'PAUSED', 'Recovered schedule became active')
            desktop(resume=True)
            require(not call(path=selection)[0]['paused'], 'Explicit resume did not take effect')
        worker('resume', fresh)
        print('PASS restored native files, mandatory re-pair, paused selection and explicit resume', flush=True)
        for compatible in (False, True):
            if compatible:
                worker('compatible', fresh)
            with server(fresh, destination=True):
                issues = call(path=API + '/sync')[0]['issues']
                require(sum(issue['reason'] == 'LAYOUT' for issue in issues) == 1, 'Existing layout conflict lost')
                require(len(issues) == (1 if compatible else 2), 'Unexpected number of retained issues')
                if not compatible:
                    require(any(item['reason'] == 'UNSUPPORTED' and not item['comparison']
                                and item['name'] in ('Workshop', 'Workshop.md') for item in issues),
                            'Missing document-specific format warning')
                desktop(format_check=True, compatible=compatible, pen='pen-added' if compatible else None)
        worker('ambiguous', fresh)
        with server(fresh, destination=True):
            desktop(ambiguous=True, pen='pen-moved')
        worker('repair', fresh)
        with server(fresh, destination=True):
            desktop(repaired=True, pen='pen-erased')
        for stage, outcome in [('hold', 'held'), ('release', 'released')]:
            worker(stage, fresh)
            with server(fresh, destination=True):
                desktop(exclusion=outcome)
        for stage, outcome in [('withdraw', 'held'), ('return', 'released')]:
            worker(stage, fresh)
            with server(fresh, destination=True):
                desktop(exclusion=outcome, local_move=True)

    if WORKER.is_dir():
        # Preserve the original gated worker scenarios above. Exercise real HTTPS PUTs through a separate owner.
        automatic_sync()


async def fixture_connection(reader, writer, tls):
    # The JDK's SOCKS setting lets a nonprivileged fixture serve just the two TLS endpoints.
    # Accept only their one documentation address and fixed HTTPS port. No network forwarding.
    try:
        async with asyncio.timeout(15):
            if await reader.readexactly(4) != bytes([5, 2, 0, 2]):
                return
            writer.write(bytes([5, 0]))
            await writer.drain()
            if await reader.readexactly(10) != bytes([5, 1, 0, 1, 192, 0, 2, 1, 1, 187]):
                return
            writer.write(bytes([5, 0, 0, 1, 127, 0, 0, 1, 4, 56]))
            await writer.start_tls(tls)
        await forward(reader, writer, lambda: asyncio.open_unix_connection('/cloud.sock'))
    except (OSError, asyncio.IncompleteReadError):
        pass
    finally:
        writer.close()


async def browser_test():
    if WORKER.is_dir():
        bridge = await asyncio.start_server(
            lambda r, w: forward(r, w, lambda: asyncio.open_unix_connection('/cloud.sock')), '127.0.0.1', 3000)
        async with bridge:
            await asyncio.to_thread(exercise)
    else:
        await asyncio.to_thread(exercise)


async def isolated():
    require({name for _, name in socket.if_nameindex()} == {'lo'}, 'Expected a private loopback namespace')
    with ZipFile('/server.zip') as archive:
        archive.extractall()
    if PREVIOUS.is_file():
        require(WORKER.is_dir() and PANEL.is_file(), 'Missing upgrade fixture')
        with ZipFile(PREVIOUS) as archive:
            archive.extractall('previous')
    tls = fixture_tls()
    service = await asyncio.start_server(lambda r, w: fixture_connection(r, w, tls), '127.0.0.1', 1080)
    async with service:
        if PANEL.exists():
            browser = await asyncio.start_server(
                lambda r, w: forward(r, w, lambda: asyncio.open_connection(*LOCAL)), '127.0.0.1', 8443, ssl=tls)
            async with browser:
                await browser_test()
        else:
            await asyncio.to_thread(exercise)


def browser_mounts(browser):
    root = Path(__file__).resolve().parents[2]
    browsers = Path(os.environ.get('PLAYWRIGHT_BROWSERS_PATH', Path.home() / '.cache/ms-playwright'))
    require(shutil.which('node') and (root / 'server/web/node_modules/@playwright/test').is_dir()
            and browsers.is_dir(), 'Install the browser prerequisites first')
    command = ['--setenv', 'DAGSVERK_RIG_BROWSER', browser, '--setenv', 'PLAYWRIGHT_BROWSERS_PATH', '/browsers',
               '--ro-bind', root / 'server/web/node_modules', '/web/node_modules',
               '--ro-bind', Path(__file__).with_name('check_panel.mjs').resolve(), PANEL,
               '--ro-bind', browsers.resolve(), '/browsers', '--ro-bind', shutil.which('node'), '/node',
               '--ro-bind-try', '/etc/fonts', '/etc/fonts', '--ro-bind-try', '/etc/ld.so.cache', '/etc/ld.so.cache']
    # On minimal Linux hosts the matching distro packages can be extracted outside the checkout.
    # Limit the overlays to libraries and shared data. Installed files take precedence.
    if packages := os.environ.get('DAGSVERK_RIG_BROWSER_PACKAGES'):
        prefix = Path(packages).resolve()
        for relative in ('usr/lib/x86_64-linux-gnu', 'usr/share'):
            extra = prefix / relative
            installed = Path('/') / relative
            require(extra.is_dir() and extra.resolve() == extra and extra != installed,
                    'Use a separate extracted browser package tree with usr/lib/x86_64-linux-gnu and usr/share')
            command.extend(['--overlay-src', extra, '--overlay-src', installed, '--ro-overlay', installed])
    # Optional on minimal hosts where only DejaVu is installed. Keep the font inside this test.
    if font := os.environ.get('DAGSVERK_RIG_EMOJI_FONT'):
        require(Path(font).is_file(), 'Set DAGSVERK_RIG_EMOJI_FONT to a local Noto Color Emoji font file')
        command.extend(['--ro-bind', Path(font).resolve(), '/tmp/.local/share/fonts/NotoColorEmoji.ttf'])
    return command


def main():
    os.umask(0o077)
    if Path(__file__).resolve() == Path('/probes/check_application.py'):
        asyncio.run(isolated())
        return
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--distribution', required=True, type=Path)
    parser.add_argument('--evidence', type=Path, help='Also exercise Desktop and write synthetic screenshots')
    parser.add_argument('--browser', choices=('chromium', 'webkit'), help='Browser for --evidence (default chromium)')
    parser.add_argument('--desktop-fixture', type=Path, help=argparse.SUPPRESS)
    parser.add_argument('--postgres', type=Path, help=argparse.SUPPRESS)
    parser.add_argument('--instance-restore', action='store_true', help=argparse.SUPPRESS)
    parser.add_argument('--upgrade-from', type=Path, help=argparse.SUPPRESS)
    parser.add_argument('--test-reconnect', action='store_true', help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.browser and not args.evidence:
        parser.error('--browser requires --evidence in a fresh directory')
    if args.instance_restore and not args.desktop_fixture:
        parser.error('Instance recovery requires the disposable worker fixture')
    if args.upgrade_from and (not args.desktop_fixture or args.instance_restore or args.test_reconnect):
        parser.error('Upgrade requires its own disposable Desktop fixture')
    if args.postgres and not args.desktop_fixture:
        parser.error('PostgreSQL Desktop requires the disposable worker fixture')
    if args.desktop_fixture and not args.evidence:
        parser.error('A Desktop fixture requires --evidence')
    if args.desktop_fixture:
        disposable(Path.home(), args.desktop_fixture, SOCKET)
    if args.test_reconnect:
        home = Path.home()
        disposable(home, home / 'desktop', SOCKET)
        control = home / 'restart.sock'
        require(control.is_socket() and not control.is_symlink(), 'Missing temporary restart socket')
    dist = args.distribution.resolve()
    digest = distribution_digest(dist)
    print('Dagsverk distribution SHA-256', digest, flush=True)
    if args.upgrade_from:
        previous = args.upgrade_from.resolve()
        print('Previous distribution SHA-256', verify_upgrade(previous, digest), flush=True)
    private(ROOT)
    private(ROOT / 'run')
    check_secrets()
    require(SOCKET.is_socket(), 'Expected a seeded private rig')
    require(shutil.which('java') and shutil.which('keytool') and shutil.which('openssl'),
            'Requires a JDK and OpenSSL on PATH')
    java = Path(shutil.which('java')).resolve().parents[1]
    command = namespace() + [
        '--ro-bind', java, '/jdk', '--ro-bind', sys.base_prefix, '/python',
        '--ro-bind', dist, '/server.zip', '--ro-bind', ROOT / 'login.json', '/login.json',
        '--ro-bind', Path(__file__).resolve(), '/probes/check_application.py',
        '--ro-bind', Path(__file__).with_name('cloud_rig.py').resolve(), '/probes/cloud_rig.py']
    with tempfile.TemporaryDirectory(prefix='desktop-rig-') as work:
        captures = [] if args.upgrade_from else ['remarkable-index.png', 'remarkable-scope.png']
        if args.upgrade_from:
            command.extend(['--ro-bind', previous, PREVIOUS])
            captures.extend(['manual-previous.png', 'upgrade-before.png', 'upgrade-after.png'])
        if args.test_reconnect:
            # The new provider creates a new socket inode. Follow its name within the private run directory.
            command.extend(['--ro-bind', ROOT / 'run', '/provider', '--symlink', '/provider/cloud.sock', '/cloud.sock',
                            '--ro-bind', control, RESTART])
            captures.extend(['device-rejected.png', 'device-renewed.png'])
        else:
            command.extend(['--ro-bind', SOCKET, '/cloud.sock'])
        if args.instance_restore:
            command.extend(['--ro-bind', Path(__file__).with_name('instance_panel.mjs').resolve(), INSTANCE_PANEL])
            captures.extend(['instance-paused.png', 'format-held.png', 'format-recovered.png',
                             'pen-added.png', 'pen-moved.png', 'pen-erased.png',
                             'route-moved.png', 'route-missing.png',
                             'pin-saved.png', 'pin-moved.png',
                             'exclusion-held.png', 'exclusion-released.png',
                             'local-move-held.png', 'local-move-released.png',
                             'repeated-end.png', 'reordered.png', 'attachment-held.png', 'attachment-repaired.png'])
        if args.desktop_fixture:
            from check_cloud import client
            command.extend(['--ro-bind', Path(__file__).with_name('account_rig.py').resolve(), '/probes/account_rig.py'])
            classes = client(Path(work), dist, ('CloudProbe.java', 'WorkerProbe.java', 'FigureProbe.java',
                                                'DesktopWorkerProbe.java', 'DiagramProbe.java'))
            command.extend(['--ro-bind', classes, WORKER])
            samples = ['note.md', 'panel.png']
            if not args.upgrade_from:
                samples.append('diagram-added.records')
                if (args.desktop_fixture / 'inline.rmdoc').is_file():
                    samples.append('inline.rmdoc')
                    captures.extend(['inline-text.png', 'inline-panels.png'])
                    if (args.desktop_fixture / 'inline-detached.rmdoc').is_file():
                        samples.append('inline-detached.rmdoc')
                        captures.append('inline-review.png')
            if args.instance_restore:
                samples.extend(['original.rm', 'pen-added.rm', 'pen-moved.rm', 'pen-erased.rm'])
            for name in samples:
                file = args.desktop_fixture / name
                require(file.is_file() and not file.is_symlink() and file.stat().st_size <= 5_000_000, 'Bad Desktop fixture')
                command.extend(['--ro-bind', file.resolve(), '/desktop-fixture/' + name])
            captures.extend(['automatic-original.png', 'automatic-returned.png', 'automatic-updated.png'])
            if not args.upgrade_from:
                captures.extend(['automatic-selection.png', 'automatic-synced.png', 'restored-drawing.png',
                                 'restored-connection.png', 'remarkable-drawing.png', 'tasks-completed.png',
                                 'tasks-markdown.png', 'tasks-reopened.png', 'journal-week.png', 'peer-append.png',
                                 'route-layout.png', 'route-refreshed.png', 'route-saved.png',
                                 'automatic-prefixed.png', 'automatic-extended.png',
                                 'trip-local.png', 'trip-cloud.png', 'trip-spelling.png', 'trip-meeting.png',
                                 'trip-review.png', 'trip-restored.png',
                                 'trail-start.png', 'trail-middle.png', 'trail-finish.png',
                                 'diagram-flow.png', 'diagram-sequence.png', 'diagram-held.png', 'diagram-restored.png',
                                 'diagram-review.png', 'diagram-resolved.png', 'note-now.png', 'automatic-shifted.png'])
        if args.evidence:
            require(not args.evidence.exists(), 'Use a new evidence directory')
            root = Path(__file__).resolve().parents[2]
            screenshots = Path(work) / 'screenshots'
            screenshots.mkdir()
            command.extend(browser_mounts(args.browser or 'chromium'))
            command.extend(['--ro-bind', root / 'server/scripts/configure_accounts.py', '/probes/configure_accounts.py',
                            '--bind', screenshots, '/evidence'])
        if args.postgres:
            from postgres_rig import launcher
            command.extend(launcher(args.postgres, Path(work)))
        command.extend([PYTHON, '-E', '-s', '-B', '/probes/check_application.py'])
        result = subprocess.run(command, timeout=960 if args.instance_restore else 660)
        require(result.returncode == 0, 'Packaged application test failed')
        if args.evidence:
            args.evidence.mkdir(mode=0o700, parents=True)
            for name in captures:
                shutil.copyfile(screenshots / name, args.evidence / name)


if __name__ == '__main__':
    main()
