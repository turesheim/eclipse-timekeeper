"""Portable Dagsverk recovery against a disposable server in the private application namespace."""

import base64
from hashlib import sha256
from http.client import HTTPConnection
from io import BytesIO
import json
from pathlib import Path
import socket
from uuid import uuid4
from zipfile import ZipFile


ROOT = '/api/v1/data/account'
NATIVE = 'vault/remarkable/'


def require(value, message):
    if not value:
        raise SystemExit(message)


def request(token, method, path, body=None, *, status=200, **headers):
    headers['Authorization'] = 'Bearer ' + token
    if body is not None:
        headers['Content-Type'] = 'application/json'
        body = json.dumps(body).encode()
    conn = HTTPConnection('127.0.0.1', 8080, timeout=45)
    try:
        conn.request(method, path, body, headers)
        response = conn.getresponse()
        payload = response.read()
        require(response.status == status, f'Account recovery {method} {path} expected {status}, got {response.status}')
        return payload, response.getheader('ETag')
    finally:
        conn.close()


def digest(data):
    return sha256(data).hexdigest()


def export(token):
    return request(token, 'GET', ROOT + '/export', Accept='application/zip')[0]


def files(content, *, diagrams=False):
    """Compare the inventory and the ZIP members for each synthetic library."""
    with ZipFile(BytesIO(content)) as archive:
        index = json.loads(archive.read('archive.json'))['vault']['remarkable']
        names = [name for name in archive.namelist() if name.startswith(NATIVE)]
        require(len(names) == len(set(names)) == len(index) and set(names) == {item['path'] for item in index},
                'Missing or duplicate native recovery file')
        recovered = {}
        for item in index:
            name = item['path']
            data = archive.read(name)
            require(len(data) == item['bytes'] and digest(data) == item['sha256'], 'Wrong native file digest')
            recovered[name] = data
        require(any(name.endswith('/spans.json') for name in names), 'Missing source maps')
        mappings = [json.loads(data) for name, data in recovered.items() if name.endswith('/mapping.json')]
        held = [row for row in mappings if row.get('problem') == 'LAYOUT' and row.get('variant')]
        require(held, 'Missing layout conflict')
        pending = [row for row in mappings if 'unconfirmed' in row]
        if diagrams:
            require(not pending and len(held) == 1 and held[0]['local'] == Path('/tmp/diagrams-id').read_text(),
                    'Expected only the held Coast route diagram')
            require(Path('/tmp/diagrams.md').read_bytes() in recovered.values(), 'Missing original diagram source')
        else:
            drawing = Path('/desktop-fixture/note.md').read_bytes()
            png = Path('/desktop-fixture/panel.png').read_bytes()
            require(drawing in recovered.values() and archive.read('assets/remarkable-' + digest(png) + '.png') == png,
                    'Missing native drawing source or journal image')
            require(len(pending) == 1 and pending[0]['unconfirmed']['operation'], 'Missing pending publication')
            require(b'Return to base\nCheck supplies\n' in recovered.values(), 'Missing unconfirmed source')
        for name, data in recovered.items():
            if name.endswith('.json'):
                private = ('account', 'owner', 'connection', 'lease', 'credential', 'token', 'requested')
                require(not set(private).intersection(json.loads(data)), 'Live authority in native recovery metadata')
        return recovered


def roundtrip(reader, writer, other, *, diagrams=False):
    require(Path(__file__) == Path('/probes/account_rig.py') and Path('/desktop-fixture').is_dir()
            and {name for _, name in socket.if_nameindex()} == {'lo'}, 'Requires the private Desktop rehearsal')
    data = export(reader)
    expected = files(data, diagrams=diagrams)
    with ZipFile(BytesIO(export(other))) as empty:
        require(not any(name.startswith(NATIVE) for name in empty.namelist()), 'Native data crossed accounts')
    upload = dict(fileName='studio.zip', mediaType='application/zip', bytes=len(data), sha256=digest(data))
    path = ROOT + '/uploads'
    request(reader, 'POST', path, upload, status=403, **{'Idempotency-Key':str(uuid4())})
    content, _ = request(other, 'POST', path, upload, status=201, **{'Idempotency-Key':str(uuid4())})
    created = json.loads(content)
    path += '/' + created['id']
    request(writer, 'GET', path, status=404)
    size = created['chunkBytes']
    for index, offset in enumerate(range(0, len(data), size)):
        encoded = base64.b64encode(data[offset:offset + size]).decode('ascii')
        request(other, 'PUT', f'{path}/chunks/{index}', dict(data=encoded))
    options = dict(restoreTimeZone=False)
    _, tag = request(other, 'POST', path + '/preview', options)
    require(tag, 'Missing restore review validator')
    request(other, 'POST', path + '/import', options, status=428)
    restored, _ = request(other, 'POST', path + '/import', options, status=201, **{'If-Match':tag})
    repeated, _ = request(other, 'POST', path + '/import', options, status=201, **{'If-Match':tag})
    require(json.loads(restored) == json.loads(repeated), 'Repeated account import changed the result')
    require(files(export(other), diagrams=diagrams) == expected, 'Recovery changed native data on re-export')
    evidence = 'annotated diagrams and held layout' if diagrams else 'conflict and pending write'
    print('PASS portable restore to a second account, repeat import, exact maps, notebooks, ' + evidence, flush=True)
    return expected
