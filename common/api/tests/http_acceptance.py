#!/usr/bin/env python3
"""Black-box acceptance of a real, isolated Timekeeper HTTP server.

Requires two test owners and a read-only token for owner A. Never run on real data.
No mock server is included; missing configuration is an error, not a skipped test.
"""
import argparse
import base64
import copy
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
import re
import sys
import unittest
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener
from uuid import uuid4

from jsonschema import Draft202012Validator, FormatChecker
from test_contract import CONTRACT, REGISTRY, URI

BASE_URL = None
TOKENS = {}


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None  # Never forward a fixture token to a redirected destination.


def operation(method, path):
    clean = path.split('?')[0]
    item = CONTRACT['paths'].get(clean)
    if item is None:
        for template, candidate in CONTRACT['paths'].items():
            if re.fullmatch(re.sub(r'\\\{[^}]+\\\}', '[^/]+', re.escape(template)), clean):
                item = candidate
                break
    if item is None or method.lower() not in item:
        raise AssertionError(f'No contract operation for {method} {clean}')
    return item[method.lower()]


def resolve(value):
    while '$ref' in value:
        reference = value['$ref']
        value = CONTRACT
        for part in reference.removeprefix('#/').split('/'):
            value = value[part]
    return value


class HttpAcceptance(unittest.TestCase):
    def test_task_provider_connections_require_owned_browser_bound_grants(self):
        catalog,_=self.call('GET','/task-providers')
        self.assertEqual({'google','microsoft'},set(catalog['providers']))
        self.assertEqual({'google','microsoft'},set(catalog['readiness']))
        self.call('GET','/task-providers',owner=None,status=401)
        self.call('GET','/task-providers?owner=foreign',status=400)
        missing=str(uuid4());cookie={'Cookie':'__Host-timekeeper-browser='+'a'*43}
        self.call('GET','/task-providers/'+missing,status=404)
        self.call('PUT','/task-providers/'+missing+'/lists',body={'selectedLists':[]},headers={'If-Match':'"missing"'},status=404)
        self.call('DELETE','/task-providers/'+missing,headers={'If-Match':'"missing"'},status=404)
        self.call('POST','/task-providers/'+missing+'/refresh',status=404)
        self.call('POST','/task-providers/complete',body={'state':'z'*43,'code':'unused-fixture-code'},headers=cookie,status=409,code='TASK_PROVIDER_AUTHORIZATION_EXPIRED')
        self.call('POST','/task-providers/cancel',body={'state':'z'*43},headers=cookie,status=409,code='TASK_PROVIDER_AUTHORIZATION_EXPIRED')
        self.call('POST','/task-providers/google/authorize',owner='read',body={},headers=cookie,status=403)
        self.call('POST','/task-providers/google/authorize',body={'ownerId':'foreign'},headers=cookie,status=400)
        for provider,available in catalog['providers'].items():
            if not available:
                reason=catalog['readiness'][provider]
                self.assertIn(reason,{'TASK_PROVIDER_NOT_CONFIGURED','TASK_PROVIDER_PUBLIC_ORIGIN_REQUIRED','TASK_PROVIDER_CALLBACK_INVALID','TASK_PROVIDER_CONNECTION_UNAVAILABLE'})
                self.call('POST','/task-providers/'+provider+'/authorize',body={},headers=cookie,status=503,code=reason)
                continue
            authorization,_=self.call('POST','/task-providers/'+provider+'/authorize',body={},headers=cookie)
            from urllib.parse import parse_qs
            state=parse_qs(urlsplit(authorization['authorizationUrl']).query)['state'][0]
            self.call('POST','/task-providers/cancel',body={'state':state},headers=cookie,status=204)
            self.call('POST','/task-providers/cancel',body={'state':state},headers=cookie,status=409,code='TASK_PROVIDER_AUTHORIZATION_EXPIRED')

    def call(self, method, path, *, owner='a', body=None, headers=None, status=200, code=None):
        request_headers = {'Accept': 'application/json, application/problem+json'}
        if owner is not None:
            request_headers['Authorization'] = 'Bearer ' + TOKENS.get(owner, owner)
        request_headers.update(headers or {})
        data = None if body is None else json.dumps(body).encode()
        if data is not None:
            request_headers['Content-Type'] = 'application/json'
        request = Request(BASE_URL + path, data=data, headers=request_headers, method=method)
        try:
            response = build_opener(NoRedirect()).open(request, timeout=35)
        except HTTPError as error:
            response = error
        with response:
            actual = response.status
            response_headers = response.headers
            raw = response.read()
            self.assertIn(actual, status if isinstance(status, tuple) else (status,),
                          f'{method} {path}: expected {status}, got {actual}')
            declared = operation(method, path)['responses']
            self.assertIn(str(actual), declared)
            definition = resolve(declared[str(actual)])
            if actual == 204:
                self.assertEqual(b'', raw)
                return None, response_headers
            media = response.headers.get_content_type()
            self.assertIn(media, definition['content'])
            payload = json.loads(raw)
            schema = definition['content'][media]['schema']
            if '$ref' in schema:
                schema = {'$ref': URI + schema['$ref']}
            Draft202012Validator(schema, registry=REGISTRY, format_checker=FormatChecker()).validate(payload)
            if actual >= 400:
                self.assertEqual(actual, payload['status'])
                if code:
                    self.assertEqual(code, payload['code'])
            return payload, response_headers

    def setUp(self):
        self.created = []
        self.addCleanup(self.clean_records)
        self.prefix = 'HTTP acceptance ' + str(uuid4())
        self.project = self.create('projects', {'name': self.prefix})
        self.task = self.create('tasks', {'summary': self.prefix, 'projectId': self.project['id'],
                                          'parentTaskId': None, 'url': None})

    def create(self, resource, body, owner='a'):
        value, headers = self.call('POST', '/' + resource, body=body, owner=owner, status=201)
        self.assertRegex(headers.get('ETag', ''), CONTRACT['components']['parameters']['IfMatch']['schema']['pattern'])
        self.assertIn('Location', headers)
        self.created.append((owner, resource, value['id']))
        return value

    def clean_records(self):
        # Daily splitting can create extra IDs beneath this suite's own tasks.
        for owner, resource, identifier in list(dict.fromkeys(self.created)):
            if resource != 'tasks': continue
            query = urlencode({'from':'2000-01-01T00:00:00Z','to':'2100-01-01T00:00:00Z','taskId':identifier,'limit':500})
            page, _ = self.call('GET', '/activities?' + query, owner=owner)
            self.assertIsNone(page.get('nextCursor'), 'Fixture cleanup must include every daily record')
            self.created.extend((owner,'activities',value['id']) for value in page['items'])
        # Clean only records created by this suite, including commands/imports.
        order = {'activities': 0, 'work-sessions': 1, 'tasks': 2, 'task-sync-cursors': 3, 'task-list-sections': 4, 'task-lists': 5,
                 'task-connections': 6, 'labels': 7, 'projects': 8, 'clients': 9}
        unique = list(dict.fromkeys(reversed(self.created)))
        for owner, resource, identifier in sorted(unique, key=lambda row: order[row[1]]):
            value, headers = self.call('GET', f'/{resource}/{identifier}', owner=owner)
            self.call('DELETE', f'/{resource}/{identifier}', owner=owner,
                      headers={'If-Match': headers['ETag']}, status=204)

    def test_private_journal_bodies_have_lightweight_summaries_and_conditional_lifecycles(self):
        date = '2070-02-03'
        path = '/day-notes/' + date
        query = '/day-notes?' + urlencode({'fromDate': date, 'toDate': date})

        def cleanup():
            _, current = self.call('GET', path)
            self.call('DELETE', path, headers={'If-Match': current['ETag']}, status=204)
        self.addCleanup(cleanup)
        initial, headers = self.call('GET', path)
        self.assertEqual('', initial['body'])
        markdown = '\r\n# Private journal fixture\r\n- [ ] Øvelse\t\r\n  keep spaces  \r\n'
        note, saved = self.call('PUT', path, headers={'If-Match': headers['ETag']}, body={'body': markdown})
        self.assertEqual(markdown, note['body'])
        self.assertEqual('private, no-store', saved['Cache-Control'])
        summaries, _ = self.call('GET', query, owner='read')
        self.assertEqual([date], [row['date'] for row in summaries['items']])
        self.assertTrue(summaries['items'][0]['hasBody'])
        self.assertNotIn('body', summaries['items'][0])
        self.assertNotIn('Private journal fixture', json.dumps(summaries))
        foreign, _ = self.call('GET', path, owner='b')
        self.assertEqual('', foreign['body'])
        self.call('PUT', path, owner='b', headers={'If-Match': saved['ETag']}, body={'body': 'foreign'}, status=412)
        self.call('PUT', path, owner='read', headers={'If-Match': saved['ETag']}, body={'body': markdown}, status=403)
        self.call('DELETE', path, owner='read', headers={'If-Match': saved['ETag']}, status=403)
        self.call('GET', path, owner=None, status=401)
        self.call('GET', query, owner=None, status=401)
        labeled, labeled_headers = self.call('PUT', path, headers={'If-Match': saved['ETag']}, body={'text': 'Planning'})
        self.assertEqual(markdown, labeled['body'])
        self.call('PUT', path, headers={'If-Match': saved['ETag']}, body={'body': 'stale'}, status=412)
        self.call('PUT', path, headers={'If-Match': labeled_headers['ETag']}, body={'body': 'ø' * 100001}, status=422)
        _, deleted = self.call('DELETE', path, headers={'If-Match': labeled_headers['ETag']}, status=204)
        summaries, _ = self.call('GET', query)
        self.assertEqual('Planning', summaries['items'][0]['text'])
        self.assertFalse(summaries['items'][0]['hasBody'])
        self.call('PUT', path, headers={'If-Match': saved['ETag']}, body={'body': 'stale recreate'}, status=412)
        recreated, _ = self.call('PUT', path, headers={'If-Match': deleted['ETag']}, body={'body': markdown})
        self.assertEqual('Planning', recreated['text'])
        self.assertEqual(markdown, recreated['body'])
        self.assertGreater(recreated['version'], labeled['version'])

    def test_private_note_history_preserves_labels_and_excludes_bodies(self):
        date='2026-11-08';label='/day-labels/'+date;note='/day-notes/'+date+'/content';path='/day-notes/'+date+'/history'
        initial,_=self.call('GET',path);current,headers=self.call('GET',label)
        label_text=self.prefix+' label'
        self.call('PUT',label,body={'text':label_text},headers={'If-Match':headers['ETag']})
        current,headers=self.call('GET',note);body='PRIVATE_NOTE_BODY_'+str(uuid4())
        _,saved=self.call('PUT',note,body={'body':body},headers={'If-Match':headers['ETag']})
        self.call('DELETE',note,headers={'If-Match':saved['ETag']},status=204)
        page,headers=self.call('GET',path,owner='read')
        self.assertEqual('private, no-store',headers['Cache-Control'])
        self.assertEqual(initial['historyVersion']+3,page['historyVersion'])
        self.assertTrue(page['current']['noteDeleted']);self.assertEqual(label_text,page['current']['label'])
        self.assertNotIn('body',page['current']);self.assertNotIn(body,json.dumps(page))
        self.assertEqual('DELETE',page['items'][-1]['operation']);self.assertEqual(label_text,page['items'][-1]['newLabel'])
        first,_=self.call('GET',path+'?limit=1');self.assertIsNotNone(first['nextCursor'])
        second,_=self.call('GET',path+'?'+urlencode({'limit':1,'cursor':first['nextCursor']}))
        self.assertEqual(first['items'][0]['sequence']+1,second['items'][0]['sequence'])
        other,_=self.call('GET',path,owner='b');self.assertEqual([],other['items']);self.assertEqual('',other['current']['label'])

    def test_day_labels_have_independent_versions_and_survive_note_deletion(self):
        date='2070-02-04';label_path='/day-labels/'+date;note_path='/day-notes/'+date+'/content'
        _, label_headers=self.call('GET',label_path);empty_note,note_headers=self.call('GET',note_path)
        label, saved_label=self.call('PUT',label_path,headers={'If-Match':label_headers['ETag']},body={'text':'Independent label'})
        _, unchanged_note=self.call('GET',note_path);self.assertEqual(note_headers['ETag'],unchanged_note['ETag'])
        note, saved_note=self.call('PUT',note_path,headers={'If-Match':note_headers['ETag']},body={'body':'# Independent body'})
        _, unchanged_label=self.call('GET',label_path);self.assertEqual(saved_label['ETag'],unchanged_label['ETag'])
        self.call('PUT',label_path,owner='read',headers={'If-Match':saved_label['ETag']},body={'text':'Denied'},status=403)
        foreign,_=self.call('GET',label_path,owner='b');self.assertEqual('',foreign['text'])
        self.call('DELETE',note_path,headers={'If-Match':saved_note['ETag']},status=204)
        retained,retained_headers=self.call('GET',label_path);self.assertEqual('Independent label',retained['text']);self.assertEqual(saved_label['ETag'],retained_headers['ETag'])
        removed,_=self.call('GET',note_path);self.assertTrue(removed['deleted'])
        self.call('DELETE',label_path,headers={'If-Match':retained_headers['ETag']},status=204)
        blank,_=self.call('GET',label_path);self.assertEqual('',blank['text']);self.assertGreater(blank['version'],label['version'])

    def test_clients_own_projects_and_session_summaries_with_portable_relations(self):
        client = self.create('clients', {'name': self.prefix, 'color': '#ffee00'})
        second = self.create('projects', {'name': self.prefix + ' second', 'clientId': client['id']})
        _, project_headers = self.call('GET', '/projects/' + self.project['id'])
        project, _ = self.call('PUT', '/projects/' + self.project['id'],
                               headers={'If-Match': project_headers['ETag']},
                               body={'name': self.project['name'], 'clientId': client['id']})
        session = self.create('work-sessions', {'clientId': client['id'],
                              'summary': 'Planning\n\nDescription', 'start': '2025-10-20T08:00:00.123456789Z',
                              'end': '2025-10-20T16:00:00.987654321Z'})
        report, _ = self.call('GET', '/work-sessions/' + session['id'] + '/report')
        self.assertEqual(session, report['session'])
        projects, _ = self.call('GET', '/projects?clientId=' + client['id'])
        self.assertEqual({project['id'], second['id']}, {item['id'] for item in projects['items']})
        _, headers = self.call('GET', '/clients/' + client['id'])
        changed, _ = self.call('PUT', '/clients/' + client['id'], headers={'If-Match': headers['ETag']},
                               body={'name': self.prefix + ' renamed', 'color': '#102030'})
        self.assertEqual(client['version'] + 1, changed['version'])
        self.call('PUT', '/clients/' + client['id'], headers={'If-Match': headers['ETag']},
                  body={'name': 'Stale', 'color': '#ffffff'}, status=412, code='STALE_VERSION')
        _, headers = self.call('GET', '/clients/' + client['id'])
        self.call('DELETE', '/clients/' + client['id'], headers={'If-Match': headers['ETag']}, status=409)
        self.call('GET', '/clients/' + client['id'], owner='b', status=404)
        self.call('POST', '/clients', owner='read', body={'name': 'Read only', 'color': '#ffffff'}, status=403)
        self.call('POST', '/projects', owner='b', body={'name': 'Foreign', 'clientId': client['id']}, status=404)
        exported, _ = self.call('GET', '/data/export')
        self.assertEqual('timekeeper-domain-v3', exported['format'])
        wire = lambda item: {key: value for key, value in item.items() if key not in ('ownerId', 'version', 'state')}
        data = {'format': 'timekeeper-domain-v3', 'zoneId': 'UTC', 'clients': [wire(changed)],
                'projects': [wire(second)], 'tasks': [], 'labels': [], 'activities': [], 'workSessions': [wire(session)]}
        result, _ = self.call('POST', '/data/import', owner='b', body=data, headers=self.key(), status=201)
        kinds = {'CLIENT': 'clients', 'PROJECT': 'projects', 'WORK_SESSION': 'work-sessions'}
        remapped = {item['sourceId']: item['id'] for item in result['ids']}
        for item in result['ids']:
            if item['entityType'] in kinds:
                self.created.append(('b', kinds[item['entityType']], item['id']))
        copied, _ = self.call('GET', '/work-sessions/' + remapped[session['id']], owner='b')
        copied_project, _ = self.call('GET', '/projects/' + remapped[second['id']], owner='b')
        self.assertEqual(remapped[client['id']], copied['clientId'])
        self.assertEqual(copied['clientId'], copied_project['clientId'])
        self.assertNotIn('title', copied)
        self.assertEqual('Planning\n\nDescription', copied['summary'])
        self.assertEqual(session['start'], copied['start'])
        self.assertNotEqual(client['id'], copied['clientId'])

    @staticmethod
    def key():
        return {'Idempotency-Key': str(uuid4())}

    def start(self, task, owner='a', expected=None, headers=None, status=201):
        body = {'taskId': task['id'], 'summary': '', 'labelIds': [],
                'expectedActiveId': None if expected is None else expected['id'],
                'expectedActiveVersion': None if expected is None else expected['version']}
        value, response_headers = self.call('POST', '/activities/start', owner=owner,
                                             body=body, headers=headers or self.key(), status=status)
        self.created.append((owner, 'activities', value['id']))
        return value, response_headers, body

    def test_authentication_and_read_only_permission(self):
        for owner in (None, 'invalid-fixture-token'):
            _, headers = self.call('GET', '/projects', owner=owner, status=401, code='UNAUTHENTICATED')
            self.assertIn('Bearer', headers.get('WWW-Authenticate', ''))
        self.call('GET', '/projects/' + self.project['id'], owner='read')
        self.call('POST', '/projects', owner='read', body={'name': self.prefix},
                  status=403, code='FORBIDDEN')
        self.call('POST', '/projects', body={'name': self.prefix, 'ownerId': 'injected'},
                  status=400, code='BAD_REQUEST')

    def test_missing_stale_and_malformed_versions_never_overwrite(self):
        path = '/projects/' + self.project['id']
        original, headers = self.call('GET', path)
        etag = headers['ETag']
        self.call('PUT', path, body={'name': 'Unconditional'}, status=428, code='PRECONDITION_REQUIRED')
        for value in ['*', 'W/' + etag, '""', '"0", "1"']:
            self.call('PUT', path, body={'name': 'Malformed'}, headers={'If-Match': value},
                      status=400, code='BAD_REQUEST')
        updated, _ = self.call('PUT', path, body={'name': self.prefix + ' renamed'}, headers={'If-Match': etag})
        self.assertEqual(original['version'] + 1, updated['version'])
        self.call('PUT', path, body={'name': 'Stale'}, headers={'If-Match': etag},
                  status=412, code='STALE_VERSION')
        self.call('DELETE', path, headers={'If-Match': etag}, status=412, code='STALE_VERSION')
        current, _ = self.call('GET', path)
        self.assertEqual(updated, current)

    def test_concurrent_edits_and_identical_commands(self):
        path = '/projects/' + self.project['id']
        _, current_headers = self.call('GET', path)
        def edit(suffix):
            return self.call('PUT', path, body={'name': self.prefix + suffix},
                             headers={'If-Match': current_headers['ETag']}, status=(200, 412))[0]
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(edit, [' first', ' second']))
        self.assertEqual(1, sum(row.get('code') == 'STALE_VERSION' for row in results))
        self.assertEqual(1, sum('id' in row for row in results))
        self.call('GET', '/activities/active', status=204)
        key = self.key()
        body = {'taskId': self.task['id'], 'summary': '', 'labelIds': [],
                'expectedActiveId': None, 'expectedActiveVersion': None}
        def start(_):
            value, _ = self.call('POST', '/activities/start', body=body, headers=key, status=201)
            self.created.append(('a', 'activities', value['id']))
            return value
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(start, range(2)))
        self.assertEqual(results[0], results[1])
        self.assertFalse(results[0]['manual'])

    def test_profile_zone_is_explicit_and_versioned(self):
        original, headers = self.call('GET', '/me')
        def restore():
            _, latest_headers = self.call('GET', '/me')
            self.call('PUT', '/me', body={'zoneId': original['zoneId']},
                      headers={'If-Match': latest_headers['ETag']})
        self.addCleanup(restore)
        self.call('PUT', '/me', body={'zoneId': 'Invalid/Zone'},
                  headers={'If-Match': headers['ETag']}, status=422, code='VALIDATION')
        zone = 'Europe/Oslo' if original['zoneId'] != 'Europe/Oslo' else 'UTC'
        updated, _ = self.call('PUT', '/me', body={'zoneId': zone}, headers={'If-Match': headers['ETag']})
        self.assertEqual(zone, updated['zoneId'])
        self.assertEqual(original['version'] + 1, updated['version'])
        self.call('PUT', '/me', body={'zoneId': original['zoneId']},
                  headers={'If-Match': headers['ETag']}, status=412, code='STALE_VERSION')
        report, _ = self.call('GET', '/reports/activities?' + urlencode({
            'from': '2026-03-28T23:00:00Z', 'to': '2026-03-29T22:00:00Z', 'taskId': self.task['id']}))
        self.assertEqual(zone, report['zoneId'])

    def test_cross_owner_reads_writes_relations_and_lists(self):
        label = self.create('labels', {'name': self.prefix, 'color': '#19ABCD'})
        activity = self.create('activities', {'taskId': self.task['id'],
            'start': '2026-03-29T00:00:00Z', 'end': '2026-03-29T01:00:00Z',
            'summary': '', 'labelIds': [label['id']]})
        fixtures = [('projects', self.project, {'name': 'Foreign'}),
                    ('tasks', self.task, {'summary': 'Foreign', 'projectId': None,
                                         'parentTaskId': None, 'url': None}),
                    ('labels', label, {'name': 'Foreign', 'color': None}),
                    ('activities', activity, {'start': activity['start'], 'end': activity['end'],
                                             'summary': 'Foreign', 'labelIds': []})]
        for resource, value, body in fixtures:
            path = f'/{resource}/{value["id"]}'
            self.call('GET', path, owner='b', status=404, code='NOT_FOUND')
            self.call('PUT', path, owner='b', body=body, headers={'If-Match': '"999"'},
                      status=404, code='NOT_FOUND')
            self.call('DELETE', path, owner='b', headers={'If-Match': '"999"'},
                      status=404, code='NOT_FOUND')
            own, _ = self.call('GET', path)
            self.assertEqual(value, own)
        self.call('POST', '/tasks', owner='b', body={'projectId': self.project['id'],
                  'parentTaskId': None, 'summary': 'Foreign relation', 'url': None},
                  status=404, code='NOT_FOUND')
        other = self.create('tasks', {'projectId': None, 'parentTaskId': None,
                                     'summary': self.prefix, 'url': None}, owner='b')
        self.call('POST', '/activities', owner='b', body={'taskId': other['id'],
                  'start': activity['start'], 'end': activity['end'], 'summary': '',
                  'labelIds': [label['id']]}, status=404, code='NOT_FOUND')
        page, _ = self.call('GET', '/projects?limit=500', owner='b')
        self.assertNotIn(self.project['id'], [row['id'] for row in page['items']])
        query = urlencode({'from': activity['start'], 'to': activity['end'], 'projectId': self.project['id']})
        self.call('GET', '/activities?' + query, owner='b', status=404, code='NOT_FOUND')

    def test_duplicate_start_stop_and_owner_scoped_command_keys(self):
        self.call('GET', '/activities/active', status=204)
        key = self.key()
        first, first_headers, body = self.start(self.task, headers=key)
        replay, headers = self.call('POST', '/activities/start', body=dict(reversed(list(body.items()))),
                                    headers=key, status=201)
        self.assertEqual(first, replay)
        self.assertEqual(first_headers['ETag'], headers['ETag'])
        other = self.create('tasks', {'projectId': None, 'parentTaskId': None,
                                     'summary': self.prefix, 'url': None}, owner='b')
        second, _, _ = self.start(other, owner='b', headers=key)
        self.assertNotEqual(first['id'], second['id'])
        changed = {**body, 'summary': 'Different command'}
        self.call('POST', '/activities/start', body=changed, headers=key,
                  status=409, code='IDEMPOTENCY_KEY_REUSED')
        stop_key = {**self.key(), 'If-Match': first_headers['ETag']}
        stopped, stopped_headers = self.call('POST', f'/activities/{first["id"]}/stop', headers=stop_key)
        repeated, repeated_headers = self.call('POST', f'/activities/{first["id"]}/stop', headers=stop_key)
        self.assertEqual(stopped, repeated)
        self.assertEqual(stopped_headers['ETag'], repeated_headers['ETag'])
        self.assertIsNotNone(stopped['end'])
        replay_after_stop, _ = self.call('POST', '/activities/start', body=body, headers=key, status=201)
        self.assertEqual(first, replay_after_stop)
        self.call('GET', '/activities/active', status=204)

    def test_work_session_commands_are_durable_independent_and_owner_scoped(self):
        self.call('GET', '/work-sessions/active', status=204)
        keys = [self.key(), self.key()]
        body = {'summary': self.prefix}
        with ThreadPoolExecutor(max_workers=2) as executor:
            results = list(executor.map(lambda key: self.call('POST', '/work-sessions/start',
                body=body, headers=key, status=(201, 409)), keys))
        winners = [(index, value, headers) for index, (value, headers) in enumerate(results) if 'id' in value]
        for _, value, _ in winners:
            self.created.append(('a', 'work-sessions', value['id']))
        self.assertEqual(1, len(winners), 'Concurrent starts must create one running session')
        index, session, session_headers = winners[0]
        replay, _ = self.call('POST', '/work-sessions/start', body=body, headers=keys[index], status=201)
        self.assertEqual(session, replay)
        other, _ = self.call('POST', '/work-sessions/start', body=body, headers=keys[index], owner='b', status=201)
        self.created.append(('b', 'work-sessions', other['id']))
        self.assertNotEqual(session['id'], other['id'])
        self.call('POST', '/work-sessions/start', body=body, headers=self.key(), owner='read', status=403, code='FORBIDDEN')
        activity, activity_headers, _ = self.start(self.task)
        self.assertIsNone(activity.get('workSessionId'), 'Existing tracking may remain standalone')
        self.call('PUT', f'/activities/{activity["id"]}/work-session',
            body={'workSessionId': session['id']}, headers={'If-Match': activity_headers['ETag']}, status=409, code='CONFLICT')
        detached, _ = self.call('PUT', f'/activities/{activity["id"]}/work-session',
            body={'workSessionId': None}, headers={'If-Match': activity_headers['ETag']})
        self.assertEqual(activity, detached['activity'])
        stop_key = {**self.key(), 'If-Match': session_headers['ETag']}
        stopped, stopped_headers = self.call('POST', f'/work-sessions/{session["id"]}/stop', headers=stop_key)
        repeated, repeated_headers = self.call('POST', f'/work-sessions/{session["id"]}/stop', headers=stop_key)
        self.assertEqual(stopped, repeated)
        self.assertEqual(stopped_headers['ETag'], repeated_headers['ETag'])
        active, _ = self.call('GET', '/activities/active')
        self.assertEqual(activity, active, 'Stopping the session must not modify its active activity')
        self.assertIsNone(active['end'])
        self.call('GET', '/work-sessions/active', status=204)
        second, _ = self.call('POST', '/work-sessions/start', body=body, headers=self.key(), status=201)
        self.created.append(('a', 'work-sessions', second['id']))
        self.assertNotEqual(session['id'], second['id'])

    def test_work_session_reports_follow_overlap_and_deletion_preserves_independent_activities(self):
        interval = {'start': '2025-10-25T22:00:00.123456789Z',
                    'end': '2025-10-26T23:00:00.123456789Z', 'summary': self.prefix}
        session = self.create('work-sessions', interval)
        other_project = self.create('projects', {'name': self.prefix + ' second project'})
        other_task = self.create('tasks', {'projectId': other_project['id'], 'parentTaskId': None,
                                         'summary': self.prefix + ' second task', 'url': None})
        for task, start, end in ((self.task, '08:00:00', '12:00:00'), (other_task, '10:00:00', '14:00:00')):
            self.create('activities', {'taskId': task['id'], 'start': f'2025-10-26T{start}Z',
                'end': f'2025-10-26T{end}Z', 'summary': self.prefix, 'labelIds': [], 'workSessionId': session['id']})
        outside = self.create('activities', {'taskId': None, 'projectId': self.project['id'],
            'start': '2025-10-27T00:00:00Z', 'end': '2025-10-27T01:00:00Z', 'summary': self.prefix, 'labelIds': []})
        _, tag = self.call('GET', f'/activities/{outside["id"]}')
        self.call('PUT', f'/activities/{outside["id"]}/work-session',
            body={'workSessionId': session['id']}, headers={'If-Match': tag['ETag']}, status=409, code='CONFLICT')
        detached, _ = self.call('PUT', f'/activities/{outside["id"]}/work-session',
            body={'workSessionId': None}, headers={'If-Match': tag['ETag']})
        self.assertEqual(outside, detached['activity'])
        report, _ = self.call('GET', f'/work-sessions/{session["id"]}/report')
        self.assertEqual('PT25H', report['time']['duration'])
        self.assertEqual('PT8H', report['time']['trackedActivityTime'])
        self.assertEqual('PT6H', report['time']['allocatedTime'])
        self.assertEqual('PT19H', report['time']['unallocatedTime'])
        self.assertEqual([], report['time']['outsideSession'])
        self.assertEqual(2,len(report['activities']))
        _, tag = self.call('GET', f'/work-sessions/{session["id"]}')
        changed, _ = self.call('PUT', f'/work-sessions/{session["id"]}',
            body={**interval, 'summary': self.prefix + ' reviewed'}, headers={'If-Match': tag['ETag']})
        self.call('PUT', f'/work-sessions/{session["id"]}', body=interval,
            headers={'If-Match': tag['ETag']}, status=412, code='STALE_VERSION')
        self.assertEqual(interval['start'], changed['start'])
        self.call('GET', f'/work-sessions/{session["id"]}', owner='b', status=404, code='NOT_FOUND')
        self.call('GET', f'/work-sessions/{session["id"]}/report', owner='b', status=404, code='NOT_FOUND')
        foreign = self.create('activities', {'taskId': None, 'start': outside['start'], 'end': outside['end'],
            'summary': self.prefix, 'labelIds': []}, owner='b')
        _, foreign_tag = self.call('GET', f'/activities/{foreign["id"]}', owner='b')
        self.call('PUT', f'/activities/{foreign["id"]}/work-session', owner='b', body={'workSessionId': session['id']},
            headers={'If-Match': foreign_tag['ETag']}, status=409, code='CONFLICT')
        self.call('PUT', f'/activities/{foreign["id"]}/work-session', body={'workSessionId': None},
            headers={'If-Match': foreign_tag['ETag']}, status=404, code='NOT_FOUND')
        before={record['id']:record for record in report['activities']+[outside]}
        _, current_tag=self.call('GET',f'/work-sessions/{session["id"]}')
        moved, moved_tag=self.call('PUT',f'/work-sessions/{session["id"]}',headers={'If-Match':current_tag['ETag']},
            body={'start':outside['start'],'end':outside['end'],'summary':self.prefix+' moved'})
        context,_=self.call('GET',f'/work-sessions/{session["id"]}/report')
        self.assertEqual([outside],context['activities'])
        self.assertEqual('PT1H',context['time']['allocatedTime'])
        self.call('DELETE',f'/work-sessions/{session["id"]}',headers={'If-Match':moved_tag['ETag']},status=204)
        self.created.remove(('a','work-sessions',session['id']))
        for identity,record in before.items():
            retained,_=self.call('GET',f'/activities/{identity}')
            self.assertEqual(record,retained)

    def test_domain_v2_transfer_remaps_taskless_session_graph_atomically(self):
        project, session, activity = [str(uuid4()) for _ in range(3)]
        start, end = '2026-03-29T08:00:00.123456789Z', '2026-03-29T12:00:00.987654321Z'
        data = {'format': 'timekeeper-domain-v2', 'zoneId': 'UTC',
            'projects': [{'id': project, 'name': self.prefix + ' imported'}], 'tasks': [], 'labels': [],
            'workSessions': [{'id': session, 'start': start, 'end': end, 'summary': self.prefix}],
            'activities': [{'id': activity, 'taskId': None, 'projectId': str(uuid4()), 'workSessionId': str(uuid4()),
                'start': start, 'end': end, 'summary': self.prefix, 'labelIds': [], 'manual': True}]}
        before, _ = self.call('GET', '/data/export', owner='b')
        self.call('POST', '/data/import', owner='b', body=data, headers=self.key(), status=422, code='VALIDATION')
        after, _ = self.call('GET', '/data/export', owner='b')
        self.assertEqual(before, after)
        data['activities'][0]['projectId'] = project
        key = self.key()
        imported, _ = self.call('POST', '/data/import', owner='b', body=data, headers=key, status=201)
        kinds = {'PROJECT': 'projects', 'WORK_SESSION': 'work-sessions', 'ACTIVITY': 'activities'}
        for value in imported['ids']:
            self.created.append(('b', kinds[value['entityType']], value['id']))
            self.assertNotEqual(value['sourceId'], value['id'])
        self.assertEqual(3, len(imported['ids']))
        repeated, _ = self.call('POST', '/data/import', owner='b', body=data, headers=key, status=201)
        self.assertEqual(imported, repeated)
        ids = {value['sourceId']: value['id'] for value in imported['ids']}
        stored, _ = self.call('GET', f'/activities/{ids[activity]}', owner='b')
        self.assertIsNone(stored['taskId'])
        self.assertEqual(ids[project], stored['projectId'])
        self.assertNotIn('workSessionId', stored)
        self.assertEqual((start, end), (stored['start'], stored['end']))
        report, _ = self.call('GET', f'/work-sessions/{ids[session]}/report', owner='b')
        self.assertEqual('PT4H0.864197532S', report['time']['allocatedTime'])

    def test_atomic_switch_and_active_state_conflicts(self):
        self.call('GET', '/activities/active', status=204)
        first, _, _ = self.start(self.task)
        next_task = self.create('tasks', {'projectId': None, 'parentTaskId': None,
                                         'summary': self.prefix, 'url': None})
        key = self.key()
        second, _, request_body = self.start(next_task, expected=first, headers=key)
        old, _ = self.call('GET', '/activities/' + first['id'])
        self.assertEqual(second['start'], old['end'])
        conflict = {**request_body, 'taskId': self.task['id']}
        self.call('POST', '/activities/start', body=conflict, headers=self.key(),
                  status=409, code='ACTIVE_STATE_CHANGED')
        current, _ = self.call('GET', '/activities/active')
        self.assertEqual(second, current)
        replay, _ = self.call('POST', '/activities/start', body=request_body, headers=key, status=201)
        self.assertEqual(second, replay)
        same, _, _ = self.start(next_task, expected=second, status=200)
        self.assertEqual(second, same)

    def test_task_planning_round_trips_and_legacy_writes_preserve_it(self):
        path='/tasks/'+self.task['id']
        original, headers=self.call('GET',path)
        self.assertEqual(('NOT_STARTED',None,None),(original['status'],original['scheduledDate'],original['completedAt']))
        self.call('PUT',path+'/planning',owner='read',body={'status':'NOT_STARTED','scheduledDate':'2026-10-26','completedAt':None},
                  headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        planned, headers=self.call('PUT',path+'/planning',body={'status':'NOT_STARTED','scheduledDate':'2026-10-26','completedAt':None},
                                   headers={'If-Match':headers['ETag']})
        self.assertEqual('2026-10-26',planned['scheduledDate'])
        self.call('PUT',path+'/planning',body={'status':'COMPLETED','scheduledDate':'2026-10-27','completedAt':'2026-10-27T11:12:13Z'},
                  headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        legacy={'projectId':planned['projectId'],'parentTaskId':planned['parentTaskId'],'summary':self.prefix+' renamed','url':None}
        updated, headers=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        self.assertEqual(('NOT_STARTED','2026-10-26',None),(updated['status'],updated['scheduledDate'],updated['completedAt']))
        completed, _=self.call('PUT',path+'/planning',body={'status':'COMPLETED','scheduledDate':'2026-10-26','completedAt':'2026-10-26T11:12:13Z'},
                               headers={'If-Match':headers['ETag']})
        self.assertEqual('2026-10-26T11:12:13Z',completed['completedAt'])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK' and item['sourceId']==self.task['id']:
                restored, _=self.call('GET','/tasks/'+item['id'],owner='b')
                self.assertEqual(('COMPLETED','2026-10-26','2026-10-26T11:12:13Z'),
                                 (restored['status'],restored['scheduledDate'],restored['completedAt']))

    def test_task_checklist_is_ordered_and_survives_legacy_edits_and_export(self):
        path='/tasks/'+self.task['id']
        original, headers=self.call('GET',path)
        self.assertEqual([],original['checklistItems'])
        first={'id':str(uuid4()),'text':'Write tests','completed':False,'completedAt':None,'position':0}
        second={'id':str(uuid4()),'text':'Review','completed':True,'completedAt':'2026-10-26T11:12:13Z','position':1}
        body={'items':[first,second]}
        self.call('PUT',path+'/checklist',owner='read',body=body,headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        updated, headers=self.call('PUT',path+'/checklist',body=body,headers={'If-Match':headers['ETag']})
        self.assertEqual(body['items'],updated['checklistItems'])
        self.call('PUT',path+'/checklist',body={'items':[]},headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        self.call('PUT',path+'/checklist',body={'items':[{**first,'completedAt':second['completedAt']}]},
                  headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        self.call('PUT',path+'/checklist',body={'items':[first,{**second,'position':0}]},
                  headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        legacy={'projectId':updated['projectId'],'parentTaskId':updated['parentTaskId'],'summary':self.prefix+' renamed','url':None}
        updated, headers=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        self.assertEqual(body['items'],updated['checklistItems'])
        updated, _=self.call('PUT',path+'/planning',body={'status':'NOT_STARTED','scheduledDate':'2026-10-26','completedAt':None},
                             headers={'If-Match':headers['ETag']})
        self.assertEqual(body['items'],updated['checklistItems'])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK' and item['sourceId']==self.task['id']:
                restored, _=self.call('GET','/tasks/'+item['id'],owner='b')
                self.assertEqual(body['items'],restored['checklistItems'])

    def test_task_start_and_due_keep_date_and_wall_time_meaning(self):
        path='/tasks/'+self.task['id']
        original, headers=self.call('GET',path)
        self.assertIsNone(original['start']);self.assertIsNone(original['due'])
        start={'kind':'DATE','date':'2026-03-29'}
        due={'kind':'DATE_TIME','date':'2026-03-29','time':'02:30','timeZone':'Europe/Oslo'}
        body={'start':start,'due':due}
        self.call('PUT',path+'/timing',owner='read',body=body,headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        timed, headers=self.call('PUT',path+'/timing',body=body,headers={'If-Match':headers['ETag']})
        self.assertEqual(start,timed['start']);self.assertEqual(due,timed['due'])
        self.assertIsNone(timed['scheduledDate'])
        self.call('PUT',path+'/timing',body={'start':None,'due':None},headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        self.call('PUT',path+'/timing',body={'start':start,'due':{'kind':'DATE_TIME','date':'2026-03-29','time':'02:30'}},
                  headers={'If-Match':headers['ETag']},status=400,code='BAD_REQUEST')
        legacy={'projectId':timed['projectId'],'parentTaskId':timed['parentTaskId'],'summary':self.prefix+' renamed','url':None}
        updated, headers=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        self.assertEqual((start,due),(updated['start'],updated['due']))
        updated, headers=self.call('PUT',path+'/planning',body={'status':'NOT_STARTED','scheduledDate':'2026-03-29','completedAt':None},
                                   headers={'If-Match':headers['ETag']})
        self.assertEqual((start,due),(updated['start'],updated['due']))
        updated, headers=self.call('PUT',path+'/checklist',body={'items':[]},headers={'If-Match':headers['ETag']})
        self.assertEqual((start,due),(updated['start'],updated['due']))
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK' and item['sourceId']==self.task['id']:
                restored, _=self.call('GET','/tasks/'+item['id'],owner='b')
                self.assertEqual((start,due),(restored['start'],restored['due']))
        windows={'start':None,'due':{'kind':'DATE_TIME','date':'2026-11-01','time':'01:30','timeZone':'Pacific Standard Time'}}
        windows_result, headers=self.call('PUT',path+'/timing',body=windows,headers={'If-Match':headers['ETag']})
        self.assertEqual(windows['due'],windows_result['due'])
        cleared, _=self.call('PUT',path+'/timing',body={'start':None,'due':None},headers={'If-Match':headers['ETag']})
        self.assertIsNone(cleared['start']);self.assertIsNone(cleared['due'])

    def test_task_priority_flag_and_urgency_remain_independent(self):
        path='/tasks/'+self.task['id']
        original, headers=self.call('GET',path)
        self.assertEqual(('UNSPECIFIED',False,False),(original['priority'],original['flagged'],original['urgent']))
        important={'priority':'HIGH','flagged':True,'urgent':False}
        self.call('PUT',path+'/importance',owner='read',body=important,headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        updated, headers=self.call('PUT',path+'/importance',body=important,headers={'If-Match':headers['ETag']})
        self.assertEqual(important,{key:updated[key] for key in important})
        self.call('PUT',path+'/importance',body={'priority':'LOW','flagged':False,'urgent':True},
                  headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        self.call('PUT',path+'/importance',body={'priority':'UNKNOWN','flagged':False,'urgent':False},
                  headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        legacy={'projectId':updated['projectId'],'parentTaskId':updated['parentTaskId'],'summary':self.prefix+' renamed','url':None}
        updated, headers=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        updated, headers=self.call('PUT',path+'/planning',body={'status':'NOT_STARTED','scheduledDate':None,'completedAt':None},
                                   headers={'If-Match':headers['ETag']})
        updated, headers=self.call('PUT',path+'/checklist',body={'items':[]},headers={'If-Match':headers['ETag']})
        updated, headers=self.call('PUT',path+'/timing',body={'start':None,'due':None},headers={'If-Match':headers['ETag']})
        self.assertEqual(important,{key:updated[key] for key in important})
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK' and item['sourceId']==self.task['id']:
                restored, _=self.call('GET','/tasks/'+item['id'],owner='b')
                self.assertEqual(important,{key:restored[key] for key in important})
        normal={'priority':'NORMAL','flagged':False,'urgent':True}
        changed, headers=self.call('PUT',path+'/importance',body=normal,headers={'If-Match':headers['ETag']})
        self.assertEqual(normal,{key:changed[key] for key in normal})
        cleared, _=self.call('PUT',path+'/importance',body={'priority':'UNSPECIFIED','flagged':False,'urgent':False},
                              headers={'If-Match':headers['ETag']})
        self.assertEqual(('UNSPECIFIED',False,False),(cleared['priority'],cleared['flagged'],cleared['urgent']))

    def test_task_notes_survive_legacy_updates_and_archive(self):
        path='/tasks/'+self.task['id']
        original, headers=self.call('GET',path)
        self.assertEqual({'format':'TEXT','content':''},original['body'])
        note={'format':'HTML','content':'<p>Review <strong>draft</strong></p>'}
        self.call('PUT',path+'/body',owner='read',body=note,headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        updated, headers=self.call('PUT',path+'/body',body=note,headers={'If-Match':headers['ETag']})
        self.assertEqual(note,updated['body'])
        self.call('PUT',path+'/body',body={'format':'TEXT','content':'wrong'},headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        self.call('PUT',path+'/body',body={'format':'MARKDOWN','content':'wrong'},headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        legacy={'projectId':updated['projectId'],'parentTaskId':updated['parentTaskId'],'summary':self.prefix+' renamed','url':None}
        updated, headers=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        updated, headers=self.call('PUT',path+'/planning',body={'status':'NOT_STARTED','scheduledDate':None,'completedAt':None},headers={'If-Match':headers['ETag']})
        updated, headers=self.call('PUT',path+'/importance',body={'priority':'HIGH','flagged':True,'urgent':False},headers={'If-Match':headers['ETag']})
        self.assertEqual(note,updated['body'])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK' and item['sourceId']==self.task['id']:
                restored, _=self.call('GET','/tasks/'+item['id'],owner='b')
                self.assertEqual(note,restored['body'])
        cleared, _=self.call('PUT',path+'/body',body={'format':'TEXT','content':''},headers={'If-Match':headers['ETag']})
        self.assertEqual({'format':'TEXT','content':''},cleared['body'])

    def test_external_source_metadata_is_scoped_and_survives_legacy_link_and_archive(self):
        path='/tasks/'+self.task['id']
        ref={'providerId':'google','repositoryId':'account/list','externalId':str(uuid4()),'externalUrl':None}
        source={'createdAt':'2026-10-01T10:00:00Z','modifiedAt':'2026-10-26T10:00:00Z',
                'remoteEtag':'"remote-1"','remoteRevision':'revision-1'}
        original, headers=self.call('GET',path)
        linked, headers=self.call('PUT',path+'/external-references',body={**ref,'source':source},headers={'If-Match':headers['ETag']})
        self.assertEqual(source,linked['externalReferences'][0]['source'])
        linked, headers=self.call('PUT',path+'/external-references',body=ref,headers={'If-Match':headers['ETag']})
        self.assertEqual(source,linked['externalReferences'][0]['source'])
        replacement={**source,'remoteEtag':'"remote-2"','modifiedAt':None}
        body={key:ref[key] for key in ('providerId','repositoryId','externalId')}
        body['source']=replacement
        self.call('PUT',path+'/external-references/source',owner='read',body=body,
                  headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        self.call('PUT',path+'/external-references/source',body=body,
                  headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        updated, headers=self.call('PUT',path+'/external-references/source',body=body,headers={'If-Match':headers['ETag']})
        self.assertEqual(replacement,updated['externalReferences'][0]['source'])
        legacy={'projectId':updated['projectId'],'parentTaskId':updated['parentTaskId'],'summary':self.prefix+' renamed','url':None}
        updated, headers=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        self.assertEqual(replacement,updated['externalReferences'][0]['source'])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK' and item['sourceId']==self.task['id']:
                restored, _=self.call('GET','/tasks/'+item['id'],owner='b')
                self.assertEqual(replacement,restored['externalReferences'][0]['source'])
        cleared={key:None for key in source}
        cleared_result, _=self.call('PUT',path+'/external-references/source',body={**body,'source':cleared},
                                    headers={'If-Match':headers['ETag']})
        self.assertEqual(cleared,cleared_result['externalReferences'][0]['source'])

    def test_explicit_task_deletion_retains_provider_identity_tombstone(self):
        ref={'providerId':'google','repositoryId':self.prefix+'/list','externalId':'old','externalUrl':None}
        task=self.create('tasks',{'summary':self.prefix+' deleted','projectId':None,'parentTaskId':None,'url':None,'externalReferences':[ref]})
        path='/tasks/'+task['id']
        replacement={'previous':{key:ref[key] for key in ('providerId','repositoryId','externalId')},'current':{**ref,'externalId':'new'}}
        _, headers=self.call('GET',path)
        _, headers=self.call('PUT',path+'/external-references/replace',body=replacement,headers={'If-Match':headers['ETag']})
        self.call('DELETE',path,headers={'If-Match':headers['ETag']},status=204)
        self.created.remove(('a','tasks',task['id']))
        tombstone, _=self.call('GET','/task-tombstones/'+task['id'])
        self.assertEqual('LOCAL_DELETED',tombstone['reason'])
        self.assertEqual(task['id'],tombstone['id'])
        self.assertEqual(task['id'],tombstone['taskId'])
        self.assertEqual({'old','new'},{item['externalId'] for item in tombstone['externalReferences']})
        query=urlencode({key:ref[key] for key in ('providerId','repositoryId','externalId')})
        found, _=self.call('GET','/task-tombstones/by-external-reference?'+query)
        self.assertEqual(tombstone,found)
        second=self.create('tasks',{'summary':self.prefix+' recreated','projectId':None,'parentTaskId':None,'url':None,'externalReferences':[ref]})
        _, second_headers=self.call('GET','/tasks/'+second['id'])
        self.call('DELETE','/tasks/'+second['id'],headers={'If-Match':second_headers['ETag']},status=204)
        self.created.remove(('a','tasks',second['id']))
        latest, _=self.call('GET','/task-tombstones/by-external-reference?'+query)
        self.assertEqual(second['id'],latest['taskId'])
        self.call('GET','/task-tombstones/'+task['id'],owner='b',status=404,code='NOT_FOUND')
        page, _=self.call('GET','/task-tombstones?limit=500')
        self.assertIn(task['id'],{item['id'] for item in page['items']})
        exported, _=self.call('GET','/data/export')
        self.assertIn(task['id'],{item['taskId'] for item in exported['taskTombstones']})
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK_TOMBSTONE' and item['sourceId']==task['id']:
                restored, _=self.call('GET','/task-tombstones/'+item['id'],owner='b')
                self.assertEqual(task['id'],restored['taskId'])
                self.assertEqual(tombstone['externalReferences'],restored['externalReferences'])
        self.call('GET',path,status=404,code='NOT_FOUND')

    def test_external_sync_baseline_is_atomic_preserved_and_clearable(self):
        path='/tasks/'+self.task['id']
        ref={'providerId':'google','repositoryId':self.prefix+'/list','externalId':'old','externalUrl':None}
        source={'createdAt':None,'modifiedAt':'2026-10-26T10:00:00Z','remoteEtag':'"r1"','remoteRevision':None}
        baseline={'version':1,'capturedAt':'2026-10-26T10:01:00Z','fields':{'summary':'Agreed','status':'NOT_STARTED'}}
        _, headers=self.call('GET',path)
        linked, headers=self.call('PUT',path+'/external-references',body=ref,headers={'If-Match':headers['ETag']})
        request={key:ref[key] for key in ('providerId','repositoryId','externalId')}
        request.update(source=source,baseline=baseline)
        self.call('PUT',path+'/external-references/sync-state',body=request,headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        self.call('PUT',path+'/external-references/sync-state',body={**request,'baseline':{**baseline,'fields':{'accessToken':'secret'}}},headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        updated, headers=self.call('PUT',path+'/external-references/sync-state',body=request,headers={'If-Match':headers['ETag']})
        self.assertEqual(source,updated['externalReferences'][0]['source'])
        self.assertEqual(baseline,updated['externalReferences'][0]['baseline'])
        legacy={'projectId':updated['projectId'],'parentTaskId':updated['parentTaskId'],'summary':self.prefix+' edited','url':None}
        updated, headers=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        self.assertEqual(baseline,updated['externalReferences'][0]['baseline'])
        changed, headers=self.call('PUT',path+'/external-references/replace',body={'previous':{key:ref[key] for key in ('providerId','repositoryId','externalId')},'current':{**ref,'externalId':'new'}},headers={'If-Match':headers['ETag']})
        self.assertEqual(baseline,changed['externalReferences'][0]['baseline'])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK' and item['sourceId']==self.task['id']:
                restored, _=self.call('GET','/tasks/'+item['id'],owner='b')
                self.assertEqual(baseline,restored['externalReferences'][0]['baseline'])
        request['externalId']='new'
        cleared, _=self.call('PUT',path+'/external-references/sync-state',body={**request,'baseline':None},headers={'If-Match':headers['ETag']})
        self.assertNotIn('baseline',cleared['externalReferences'][0])

    def test_remote_identity_replacement_preserves_lookup_and_transfer(self):
        path='/tasks/'+self.task['id']
        old={'providerId':'microsoft','repositoryId':self.prefix+'/list-a','externalId':'old'}
        new={'providerId':'microsoft','repositoryId':self.prefix+'/list-b','externalId':'new','externalUrl':None}
        other={'providerId':'microsoft','repositoryId':self.prefix+'/list-c','externalId':'taken','externalUrl':None}
        source={'createdAt':'2026-10-01T10:00:00Z','modifiedAt':'2026-10-26T10:00:00Z','remoteEtag':'"old"','remoteRevision':None}
        original, headers=self.call('GET',path)
        linked, headers=self.call('PUT',path+'/external-references',body={**old,'externalUrl':None,'source':source},headers={'If-Match':headers['ETag']})
        other_task=self.create('tasks',{'summary':self.prefix+' other','projectId':None,'parentTaskId':None,'url':None,'externalReferences':[other]})
        request={'previous':old,'current':new}
        self.call('PUT',path+'/external-references/replace',body=request,owner='read',headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        self.call('PUT',path+'/external-references/replace',body=request,headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        self.call('PUT',path+'/external-references/replace',body={'previous':old,'current':other},headers={'If-Match':headers['ETag']},status=409,code='CONFLICT')
        changed, headers=self.call('PUT',path+'/external-references/replace',body=request,headers={'If-Match':headers['ETag']})
        self.assertEqual([old],changed['externalAliases'])
        self.assertEqual(new['externalId'],changed['externalReferences'][0]['externalId'])
        self.assertEqual(source,changed['externalReferences'][0]['source'])
        for identity in (old,new):
            found,_=self.call('GET','/tasks/by-external-reference?'+urlencode({key:identity[key] for key in old}))
            self.assertEqual(self.task['id'],found['id'])
        legacy={'projectId':changed['projectId'],'parentTaskId':changed['parentTaskId'],'summary':self.prefix+' renamed','url':None}
        changed,headers=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        self.assertEqual([old],changed['externalAliases'])
        exported,_=self.call('GET','/data/export')
        imported,_=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK' and item['sourceId']==self.task['id']:
                restored,_=self.call('GET','/tasks/'+item['id'],owner='b')
                self.assertEqual([old],restored['externalAliases'])
                for identity in (old,new):
                    found,_=self.call('GET','/tasks/by-external-reference?'+urlencode({key:identity[key] for key in old}),owner='b')
                    self.assertEqual(item['id'],found['id'])
        unlinked,_=self.call('DELETE',path+'/external-references?'+urlencode({key:new[key] for key in old}),headers={'If-Match':headers['ETag']})
        self.assertEqual([old],unlinked['externalAliases'])
        self.call('GET','/tasks/by-external-reference?'+urlencode({key:new[key] for key in old}),status=404,code='NOT_FOUND')
        self.assertEqual(other_task['id'],self.call('GET','/tasks/by-external-reference?'+urlencode({key:other[key] for key in old}))[0]['id'])

    def test_recurrence_series_and_occurrence_exceptions_are_independent(self):
        path='/tasks/'+self.task['id']
        day={'kind':'DATE','date':'2026-10-26'}
        moved={'kind':'DATE','date':'2026-10-27'}
        series={'rule':'FREQ=WEEKLY;BYDAY=MO','end':'COUNT','until':None,'count':8}
        occurrence={'original':day,'movedTo':moved,'state':'COMPLETED','completedAt':'2026-10-27T12:00:00Z'}
        original,headers=self.call('GET',path)
        self.assertEqual({'series':None,'occurrences':[]},original['recurrence'])
        request={'series':series,'occurrences':[]}
        self.call('PUT',path+'/recurrence',owner='read',body=request,headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        updated,headers=self.call('PUT',path+'/recurrence',body=request,headers={'If-Match':headers['ETag']})
        self.assertEqual(series,updated['recurrence']['series'])
        self.call('PUT',path+'/occurrences',body={'occurrences':[occurrence]},headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        updated,headers=self.call('PUT',path+'/occurrences',body={'occurrences':[occurrence]},headers={'If-Match':headers['ETag']})
        self.assertEqual([occurrence],updated['recurrence']['occurrences'])
        self.assertEqual(series,updated['recurrence']['series'])
        self.call('PUT',path+'/occurrences',body={'occurrences':[occurrence,occurrence]},headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        self.call('PUT',path+'/recurrence',body={'series':None,'occurrences':[occurrence]},headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        legacy={'projectId':updated['projectId'],'parentTaskId':updated['parentTaskId'],'summary':self.prefix+' renamed','url':None}
        updated,headers=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        self.assertEqual({'series':series,'occurrences':[occurrence]},updated['recurrence'])
        exported,_=self.call('GET','/data/export')
        imported,_=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK' and item['sourceId']==self.task['id']:
                restored,_=self.call('GET','/tasks/'+item['id'],owner='b')
                self.assertEqual(updated['recurrence'],restored['recurrence'])
        cleared,_=self.call('PUT',path+'/recurrence',body={'series':None,'occurrences':[]},headers={'If-Match':headers['ETag']})
        self.assertEqual({'series':None,'occurrences':[]},cleared['recurrence'])

    def test_typed_reminders_survive_legacy_writes_and_transfer(self):
        path='/tasks/'+self.task['id']
        reminders=[
            {'id':str(uuid4()),'kind':'ABSOLUTE','at':{'kind':'DATE_TIME','date':'2026-10-26','time':'09:00','timeZone':'Europe/Oslo'}},
            {'id':str(uuid4()),'kind':'RELATIVE','anchor':'DUE','offsetMinutes':30},
            {'id':str(uuid4()),'kind':'LOCATION','latitude':59.9,'longitude':10.7,'radiusMeters':100,'transition':'ARRIVE'},
            {'id':str(uuid4()),'kind':'CAR','event':'DISCONNECT'},
            {'id':str(uuid4()),'kind':'MESSAGE','contactKey':'contact-1'}]
        original,headers=self.call('GET',path)
        self.assertEqual([],original['reminders'])
        self.call('PUT',path+'/reminders',owner='read',body={'reminders':reminders},headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        updated,headers=self.call('PUT',path+'/reminders',body={'reminders':reminders},headers={'If-Match':headers['ETag']})
        self.assertEqual(reminders,updated['reminders'])
        self.call('PUT',path+'/reminders',body={'reminders':[]},headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        self.call('PUT',path+'/reminders',body={'reminders':reminders+[reminders[0]]},headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        self.call('PUT',path+'/reminders',body={'reminders':[{'id':str(uuid4()),'kind':'ABSOLUTE','at':{'kind':'DATE','date':'2026-10-26'}}]},headers={'If-Match':headers['ETag']},status=400,code='BAD_REQUEST')
        legacy={'projectId':updated['projectId'],'parentTaskId':updated['parentTaskId'],'summary':self.prefix+' renamed','url':None}
        updated,headers=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        self.assertEqual(reminders,updated['reminders'])
        exported,_=self.call('GET','/data/export')
        imported,_=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK' and item['sourceId']==self.task['id']:
                restored,_=self.call('GET','/tasks/'+item['id'],owner='b')
                self.assertEqual(reminders,restored['reminders'])
        cleared,_=self.call('PUT',path+'/reminders',body={'reminders':[]},headers={'If-Match':headers['ETag']})
        self.assertEqual([],cleared['reminders'])

    def test_task_metadata_keeps_provider_source_links_distinct(self):
        path='/tasks/'+self.task['id']
        links=[{'id':str(uuid4()),'kind':'LOCAL','url':'https://example.invalid/local','title':'Local link','providerId':None,'remoteId':None},
               {'id':str(uuid4()),'kind':'PROVIDER_SOURCE','url':'https://tasks.google.com/task/1','title':'Source','providerId':'google','remoteId':None},
               {'id':str(uuid4()),'kind':'PROVIDER_LINKED','url':'https://example.invalid/resource','title':'Linked','providerId':'microsoft','remoteId':'link-1'}]
        metadata={'tags':['Home'],'categories':['Blue Category'],'links':links}
        original,headers=self.call('GET',path)
        self.assertEqual({'tags':[],'categories':[],'links':[]},original['metadata'])
        self.call('PUT',path+'/metadata',owner='read',body=metadata,headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        updated,headers=self.call('PUT',path+'/metadata',body=metadata,headers={'If-Match':headers['ETag']})
        self.assertEqual(metadata,updated['metadata'])
        self.assertIsNone(updated['url'])
        self.call('PUT',path+'/metadata',body={**metadata,'links':links+[links[0]]},headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        legacy={'projectId':updated['projectId'],'parentTaskId':updated['parentTaskId'],'summary':self.prefix+' renamed','url':None}
        updated,headers=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        self.assertEqual(metadata,updated['metadata'])
        exported,_=self.call('GET','/data/export')
        imported,_=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions','TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK' and item['sourceId']==self.task['id']:
                restored,_=self.call('GET','/tasks/'+item['id'],owner='b')
                self.assertEqual(metadata,restored['metadata'])
        cleared,_=self.call('PUT',path+'/metadata',body={'tags':[],'categories':[],'links':[]},headers={'If-Match':headers['ETag']})
        self.assertEqual({'tags':[],'categories':[],'links':[]},cleared['metadata'])

    def test_connection_capabilities_are_conditional_and_portable(self):
        account={'providerId':'google','remoteAccountId':str(uuid4()),'name':'Capabilities',
                 'readable':True,'writable':True,'enabled':True}
        connection=self.create('task-connections',account)
        path='/task-connections/'+connection['id']
        self.assertEqual({'version':1,'providerApiVersion':'unknown','fields':{}},connection['capabilities'])
        body={'version':1,'providerApiVersion':'tasks-v1',
              'fields':{'scheduledDate':{'readable':True,'writable':True,'deletable':False,'note':None},
                        'links':{'readable':True,'writable':False,'deletable':False,'note':'Output only'}}}
        current,headers=self.call('GET',path)
        self.call('PUT',path+'/capabilities',owner='read',body=body,headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        self.call('PUT',path+'/capabilities',body=body,headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        invalid={'version':1,'providerApiVersion':'tasks-v1','fields':{'links':{'readable':True,'writable':False,'deletable':True,'note':None}}}
        self.call('PUT',path+'/capabilities',body=invalid,headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        updated,headers=self.call('PUT',path+'/capabilities',body=body,headers={'If-Match':headers['ETag']})
        self.assertEqual(body,updated['capabilities'])
        legacy={key:updated[key] for key in ('name','readable','writable','enabled')}
        updated,headers=self.call('PUT',path,body={**legacy,'name':'Renamed'},headers={'If-Match':headers['ETag']})
        self.assertEqual(body,updated['capabilities'])
        exported,_=self.call('GET','/data/export')
        imported,_=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions','TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists'}
        for item in imported['ids']:
            if item['entityType'] in resources:
                self.created.append(('b',resources[item['entityType']],item['id']))
            if item['entityType']=='TASK_CONNECTION' and item['sourceId']==connection['id']:
                restored,_=self.call('GET','/task-connections/'+item['id'],owner='b')
                self.assertEqual(body,restored['capabilities'])

    def test_provider_list_sections_are_owned_and_idempotent(self):
        connection=self.create('task-connections',{'providerId':'apple','remoteAccountId':str(uuid4()),'name':'iCloud',
                  'readable':True,'writable':False,'enabled':True})
        task_list=self.create('task-lists',{'connectionId':connection['id'],'remoteListId':str(uuid4()),'name':'Groceries',
                  'kind':'STANDARD','readable':True,'writable':False,'shared':False,'owner':True,'present':True,'position':0})
        source={'taskListId':task_list['id'],'remoteSectionId':'produce','name':'Produce','kind':'GROCERY_CATEGORY',
                'position':1,'present':True,'writable':False}
        section=self.create('task-list-sections',source)
        repeated, _=self.call('POST','/task-list-sections',body=source,status=200)
        self.assertEqual(section['id'],repeated['id'])
        self.call('POST','/task-list-sections',body={**source,'name':'Vegetables'},status=409,code='CONFLICT')
        listed, _=self.call('GET','/task-list-sections?'+urlencode({'listId':task_list['id']}))
        self.assertEqual([section['id']],[item['id'] for item in listed['items']])
        self.call('GET','/task-list-sections/'+section['id'],owner='b',status=404,code='NOT_FOUND')
        reference={'providerId':'apple','repositoryId':connection['remoteAccountId']+'/'+task_list['remoteListId'],
                   'externalId':str(uuid4()),'externalUrl':None,'taskListId':task_list['id'],'sectionId':section['id']}
        task_path='/tasks/'+self.task['id']
        _, task_headers=self.call('GET',task_path)
        self.call('PUT',task_path+'/external-references',body={**reference,'sectionId':str(uuid4())},
                  headers={'If-Match':task_headers['ETag']},status=404,code='NOT_FOUND')
        linked, task_headers=self.call('PUT',task_path+'/external-references',body=reference,
                                       headers={'If-Match':task_headers['ETag']})
        self.assertEqual(section['id'],linked['externalReferences'][0]['sectionId'])
        legacy={key:reference[key] for key in ('providerId','repositoryId','externalId','externalUrl')}
        linked, task_headers=self.call('PUT',task_path+'/external-references',body=legacy,
                                       headers={'If-Match':task_headers['ETag']})
        self.assertEqual(section['id'],linked['externalReferences'][0]['sectionId'])
        _, list_headers=self.call('GET','/task-lists/'+task_list['id'])
        self.call('DELETE','/task-lists/'+task_list['id'],headers={'If-Match':list_headers['ETag']},status=409,code='CONFLICT')
        _, headers=self.call('GET','/task-list-sections/'+section['id'])
        self.call('DELETE','/task-list-sections/'+section['id'],headers={'If-Match':headers['ETag']},status=409,code='CONFLICT')
        replacement={key:source[key] for key in ('name','kind','position','present','writable')}
        self.call('PUT','/task-list-sections/'+section['id'],body=replacement,owner='read',headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        changed, headers=self.call('PUT','/task-list-sections/'+section['id'],body={**replacement,'present':False},headers={'If-Match':headers['ETag']})
        self.assertFalse(changed['present'])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        kinds={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities',
               'WORK_SESSION':'work-sessions','TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists',
               'TASK_SECTION':'task-list-sections'}
        mappings={item['sourceId']:item['id'] for item in imported['ids']}
        for item in imported['ids']:
            if item['entityType'] in kinds:self.created.append(('b',kinds[item['entityType']],item['id']))
        restored, _=self.call('GET','/task-list-sections/'+mappings[section['id']],owner='b')
        self.assertEqual(mappings[task_list['id']],restored['taskListId'])
        self.assertFalse(restored['present'])
        copied, _=self.call('GET','/tasks/'+mappings[self.task['id']],owner='b')
        self.assertEqual(mappings[section['id']],copied['externalReferences'][0]['sectionId'])
        location={key:reference[key] for key in ('providerId','repositoryId','externalId')}
        location.update({'taskListId':None,'sectionId':None})
        unlinked, _=self.call('PUT',task_path+'/external-references/location',body=location,
                              headers={'If-Match':task_headers['ETag']})
        self.assertNotIn('sectionId',unlinked['externalReferences'][0])
        self.assertNotIn('taskListId',unlinked['externalReferences'][0])
        self.call('DELETE','/task-list-sections/'+section['id'],headers={'If-Match':headers['ETag']},status=204)
        self.created.remove(('a','task-list-sections',section['id']))

    def test_provider_accounts_and_lists_are_owned_idempotent_and_portable(self):
        account={'providerId':'microsoft','remoteAccountId':str(uuid4()),'name':'Personal',
                 'readable':True,'writable':True,'enabled':True}
        connection=self.create('task-connections',account)
        replay, _=self.call('POST','/task-connections',body=account,status=200)
        self.assertEqual(connection['id'],replay['id'])
        self.call('POST','/task-connections',body={**account,'name':'Changed'},status=409,code='CONFLICT')
        task_list={'connectionId':connection['id'],'remoteListId':str(uuid4()),'name':'Flagged emails',
                   'kind':'BUILT_IN','readable':True,'writable':False,'shared':False,'owner':True,
                   'present':True,'position':0}
        linked=self.create('task-lists',task_list)
        replay, _=self.call('POST','/task-lists',body=task_list,status=200)
        self.assertEqual(linked['id'],replay['id'])
        listed, _=self.call('GET','/task-lists?'+urlencode({'connectionId':connection['id']}))
        self.assertEqual([linked['id']],[item['id'] for item in listed['items']])
        foreign, _=self.call('GET','/task-lists',owner='b')
        self.assertNotIn(linked['id'],[item['id'] for item in foreign['items']])
        self.call('GET','/task-lists/'+linked['id'],owner='b',status=404,code='NOT_FOUND')
        self.call('DELETE','/task-connections/'+connection['id'],
                  headers={'If-Match':self.call('GET','/task-connections/'+connection['id'])[1]['ETag']},status=409,code='CONFLICT')
        _, headers=self.call('GET','/task-lists/'+linked['id'])
        self.call('PUT','/task-lists/'+linked['id'],owner='read',body={key:task_list[key] for key in
                  ('name','kind','readable','writable','shared','owner','present','position')},
                  headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        updated, headers=self.call('PUT','/task-lists/'+linked['id'],body={**{key:task_list[key] for key in
                  ('name','kind','readable','writable','shared','owner','present','position')},'present':False},
                  headers={'If-Match':headers['ETag']})
        self.assertFalse(updated['present'])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        kinds={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities',
               'WORK_SESSION':'work-sessions','TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists'}
        mappings={item['sourceId']:item['id'] for item in imported['ids']}
        for item in imported['ids']:
            if item['entityType'] in kinds:
                self.created.append(('b',kinds[item['entityType']],item['id']))
        restored, _=self.call('GET','/task-lists/'+mappings[linked['id']],owner='b')
        self.assertEqual(mappings[connection['id']],restored['connectionId'])
        self.assertFalse(restored['present'])

    def test_portable_import_remaps_sync_baselines_and_unassigned_subtasks(self):
        connection=self.create('task-connections',{'providerId':'fixture','remoteAccountId':str(uuid4()),
                    'name':'Baseline transfer','readable':True,'writable':True,'enabled':True})
        task_list=self.create('task-lists',{'connectionId':connection['id'],'remoteListId':str(uuid4()),
                    'name':'Baseline list','kind':'STANDARD','readable':True,'writable':True,'shared':False,'owner':True,'present':True,'position':0})
        section=self.create('task-list-sections',{'taskListId':task_list['id'],'remoteSectionId':str(uuid4()),
                    'name':'Section','kind':'STANDARD','position':0,'present':True,'writable':True})
        cp='/task-connections/'+connection['id']
        field={'readable':True,'writable':True,'deletable':True,'note':None}
        self.call('PUT',cp+'/capabilities',body={'version':1,'providerApiVersion':'test-v1',
                  'fields':{name:field for name in ('parentTaskId','siblingOrder','taskListId','sectionId')}},
                  headers={'If-Match':self.call('GET',cp)[1]['ETag']})
        child=self.create('tasks',{'summary':'Child with baseline','projectId':self.project['id'],'parentTaskId':self.task['id'],'url':None,'siblingOrder':4})
        later=self.create('tasks',{'summary':'Earlier historical parent','projectId':self.project['id'],'parentTaskId':None,'url':None})
        unassigned=self.create('tasks',{'summary':'Unassigned parent','projectId':None,'parentTaskId':None,'url':None})
        unassigned_child=self.create('tasks',{'summary':'Unassigned child','projectId':None,'parentTaskId':unassigned['id'],'url':None})
        fields={'parentTaskId':self.task['id'],'siblingOrder':4,'taskListId':task_list['id'],'sectionId':section['id']}
        opaque={'namespace':'fixture.tasks','version':2,'payload':copy.deepcopy(fields)}
        key={'providerId':'fixture','repositoryId':connection['remoteAccountId']+'/'+task_list['remoteListId'],'externalId':'current'}
        reference={**key,'externalUrl':None,'taskListId':task_list['id'],'sectionId':section['id'],'providerData':opaque,
                   'baseline':{'version':1,'capturedAt':'2026-10-28T10:00:00Z','fields':fields}}
        path='/tasks/'+child['id']
        _,headers=self.call('PUT',path+'/external-references',body=reference,headers={'If-Match':self.call('GET',path)[1]['ETag']})
        forward=copy.deepcopy(reference);forward['externalId']='forward';forward['baseline']['fields']['parentTaskId']=later['id']
        _,headers=self.call('PUT',path+'/external-references',body=forward,headers={'If-Match':headers['ETag']})
        missing=copy.deepcopy(reference);missing['externalId']='missing';missing['baseline']['fields'].update(
                parentTaskId=str(uuid4()),taskListId=str(uuid4()),summary='Keep historical summary')
        missing['baseline']['fields']['body']={'format':'TEXT','content':self.task['id']}
        self.call('PUT',path+'/external-references',body=missing,headers={'If-Match':headers['ETag']})
        exported,_=self.call('GET','/data/export')
        order={t['id']:i for i,t in enumerate((self.task,child,later,unassigned,unassigned_child))}
        exported['tasks'].sort(key=lambda t:order.get(t['id'],100))
        receipt=self.key()
        imported,_=self.call('POST','/data/import',owner='b',body=exported,headers=receipt,status=201)
        replay,_=self.call('POST','/data/import',owner='b',body=exported,headers=receipt,status=201)
        self.assertEqual(imported,replay)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions',
                   'TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists','TASK_SECTION':'task-list-sections'}
        mappings={item['sourceId']:item['id'] for item in imported['ids']}
        for item in imported['ids']:
            if item['entityType'] in resources:self.created.append(('b',resources[item['entityType']],item['id']))
        copied,_=self.call('GET','/tasks/'+mappings[child['id']],owner='b')
        refs={r['externalId']:r for r in copied['externalReferences']}
        expected={**fields,'parentTaskId':mappings[self.task['id']],'taskListId':mappings[task_list['id']],'sectionId':mappings[section['id']]}
        self.assertEqual(expected,refs['current']['baseline']['fields'])
        self.assertEqual(mappings[later['id']],refs['forward']['baseline']['fields']['parentTaskId'])
        self.assertEqual({k:missing['baseline']['fields'][k] for k in ('summary','body')},refs['missing']['baseline']['fields'])
        for ref in refs.values():
            self.assertEqual(opaque,ref['providerData'])
            self.assertEqual(reference['baseline']['capturedAt'],ref['baseline']['capturedAt'])
        copied_child,_=self.call('GET','/tasks/'+mappings[unassigned_child['id']],owner='b')
        self.assertEqual(mappings[unassigned['id']],copied_child['parentTaskId']);self.assertIsNone(copied_child['projectId'])
        outward,_=self.call('POST','/task-sync/export-preview',owner='b',body={**key,'taskId':mappings[child['id']],
                            'connectionId':mappings[connection['id']],'listId':mappings[task_list['id']]})
        self.assertEqual({},outward['writeFields'])
        self.assertNotIn('IDENTITY_RECONCILIATION_REQUIRED',[warning['reason'] for warning in outward['warnings']])

    def test_provider_list_and_section_envelopes_survive_transfer(self):
        connection=self.create('task-connections',{'providerId':'icloud','remoteAccountId':str(uuid4()),
                    'name':'List metadata','readable':True,'writable':True,'enabled':True})
        list_fields={'connectionId':connection['id'],'remoteListId':str(uuid4()),'name':'Groceries',
                     'kind':'STANDARD','readable':True,'writable':True,'shared':False,'owner':True,'present':True,'position':0}
        task_list=self.create('task-lists',list_fields)
        section_fields={'taskListId':task_list['id'],'remoteSectionId':str(uuid4()),'name':'Produce',
                        'kind':'GROCERY_CATEGORY','position':0,'present':True,'writable':True}
        section=self.create('task-list-sections',section_fields)
        envelope={'namespace':'icloud.reminders','version':2,'payload':{'listType':'grocery','future':{'opaque':[1,None,'keep']}}}
        for collection,record,fields in (('task-lists',task_list,list_fields),('task-list-sections',section,section_fields)):
            path='/'+collection+'/'+record['id']
            self.assertIsNone(record['providerData'])
            headers=self.call('GET',path)[1]
            self.call('PUT',path+'/provider-data',owner='b',body={'providerData':envelope},headers={'If-Match':headers['ETag']},status=404,code='NOT_FOUND')
            self.call('PUT',path+'/provider-data',owner='read',body={'providerData':envelope},headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
            updated,updated_headers=self.call('PUT',path+'/provider-data',body={'providerData':envelope},headers={'If-Match':headers['ETag']})
            self.assertEqual(envelope,updated['providerData'])
            self.call('PUT',path+'/provider-data',body={'providerData':None},headers={'If-Match':headers['ETag']},status=412,code='STALE_VERSION')
            self.call('PUT',path+'/provider-data',body={'providerData':{**envelope,'namespace':'microsoft.todo'}},headers={'If-Match':updated_headers['ETag']},status=422,code='VALIDATION')
            legacy={k:v for k,v in fields.items() if k not in ('connectionId','remoteListId','taskListId','remoteSectionId')}
            renamed,_=self.call('PUT',path,body={**legacy,'name':'Renamed'},headers={'If-Match':updated_headers['ETag']})
            self.assertEqual(envelope,renamed['providerData'])
        exported,_=self.call('GET','/data/export')
        bad=copy.deepcopy(exported)
        next(item for item in bad['taskListSections'] if item['id']==section['id'])['providerData']['namespace']='microsoft.todo'
        self.call('POST','/data/import',owner='b',body=bad,headers=self.key(),status=422,code='VALIDATION')
        imported,_=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        resources={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities','WORK_SESSION':'work-sessions',
                   'TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists','TASK_SECTION':'task-list-sections'}
        mappings={item['sourceId']:item['id'] for item in imported['ids']}
        for item in imported['ids']:
            if item['entityType'] in resources:self.created.append(('b',resources[item['entityType']],item['id']))
        for collection,record in (('task-lists',task_list),('task-list-sections',section)):
            copied,_=self.call('GET','/'+collection+'/'+mappings[record['id']],owner='b')
            self.assertEqual(envelope,copied['providerData'])
            path='/'+collection+'/'+record['id']
            cleared,_=self.call('PUT',path+'/provider-data',body={'providerData':None},headers={'If-Match':self.call('GET',path)[1]['ETag']})
            self.assertIsNone(cleared['providerData'])

    def test_provider_list_sharing_survives_legacy_writes_and_transfer(self):
        connection=self.create('task-connections',{'providerId':'microsoft','remoteAccountId':str(uuid4()),
            'name':'Work','readable':True,'writable':True,'enabled':True})
        fields={'connectionId':connection['id'],'remoteListId':str(uuid4()),'name':'Team tasks',
                'kind':'STANDARD','readable':True,'writable':True,'shared':True,'owner':False,
                'present':True,'position':0}
        task_list=self.create('task-lists',fields)
        sharing={'remoteOwnerId':'owner-1','participants':[
            {'remotePrincipalId':'owner-1','displayName':'Alex','role':'OWNER'},
            {'remotePrincipalId':'member-2','displayName':'Sam','role':'EDITOR'}]}
        path='/task-lists/'+task_list['id']
        _, headers=self.call('GET',path)
        self.call('PUT',path+'/sharing',body=sharing,owner='read',headers={'If-Match':headers['ETag']},
                  status=403,code='FORBIDDEN')
        self.call('PUT',path+'/sharing',body={**sharing,'participants':[sharing['participants'][0]]*2},
                  headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        updated, headers=self.call('PUT',path+'/sharing',body=sharing,headers={'If-Match':headers['ETag']})
        self.assertEqual(sharing,updated['sharing'])
        updated, _=self.call('PUT',path,body={key:fields[key] for key in
            ('name','kind','readable','writable','shared','owner','present','position')},
            headers={'If-Match':headers['ETag']})
        self.assertEqual(sharing,updated['sharing'])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        kinds={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities',
               'WORK_SESSION':'work-sessions','TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists'}
        mappings={item['sourceId']:item['id'] for item in imported['ids']}
        for item in imported['ids']:
            if item['entityType'] in kinds:self.created.append(('b',kinds[item['entityType']],item['id']))
        restored, _=self.call('GET','/task-lists/'+mappings[task_list['id']],owner='b')
        self.assertEqual(sharing,restored['sharing'])
        self.call('GET',path,owner='b',status=404,code='NOT_FOUND')

    def test_task_attachments_verify_content_and_remain_owner_scoped(self):
        path='/tasks/'+self.task['id']+'/attachments'
        content=b'hello task attachment\n'
        body={'fileName':'note.txt','contentType':'text/plain','bytes':len(content),
              'sha256':hashlib.sha256(content).hexdigest(),'data':base64.b64encode(content).decode(),
              'providerId':'apple','remoteId':'remote-1'}
        receipt=str(uuid4())
        self.call('POST',path,body={**body,'sha256':'0'*64},headers={'Idempotency-Key':receipt},
                  status=422,code='VALIDATION')
        created, headers=self.call('POST',path,body=body,headers={'Idempotency-Key':receipt},status=201)
        replay, _=self.call('POST',path,body=body,headers={'Idempotency-Key':receipt},status=201)
        self.assertEqual(created['id'],replay['id'])
        self.assertEqual(body['data'],created['data'])
        self.call('GET',path+'/'+created['id'],owner='b',status=404,code='NOT_FOUND')
        page, _=self.call('GET',path)
        self.assertEqual([created['id']],[item['id'] for item in page['items']])
        self.assertNotIn('data',page['items'][0])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        kinds={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities',
               'WORK_SESSION':'work-sessions','TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists',
               'TASK_SECTION':'task-list-sections'}
        mappings={item['sourceId']:item['id'] for item in imported['ids']}
        for item in imported['ids']:
            if item['entityType'] in kinds:self.created.append(('b',kinds[item['entityType']],item['id']))
        copied, _=self.call('GET','/tasks/'+mappings[self.task['id']]+'/attachments/'+mappings[created['id']],owner='b')
        self.assertEqual(mappings[self.task['id']],copied['taskId'])
        self.assertEqual(body['data'],copied['data'])
        request=Request(BASE_URL+path+'/'+created['id']+'/content',
                        headers={'Authorization':'Bearer '+TOKENS['a'],'Accept':'application/octet-stream'})
        with build_opener(NoRedirect()).open(request,timeout=35) as response:
            self.assertEqual(content,response.read())
            self.assertEqual('text/plain',response.headers.get_content_type())
            self.assertEqual('nosniff',response.headers['X-Content-Type-Options'])
            self.assertEqual('attachment',response.headers['Content-Disposition'])
        updated, newer=self.call('PUT',path+'/'+created['id'],body={**body,'fileName':'updated.txt'},
                                  headers={'If-Match':headers['ETag']})
        self.assertEqual('updated.txt',updated['fileName'])
        self.call('DELETE',path+'/'+created['id'],headers={'If-Match':headers['ETag']},status=412,code='STALE_VERSION')
        self.call('DELETE',path+'/'+created['id'],headers={'If-Match':newer['ETag']},status=204)
        self.call('GET',path+'/'+created['id'],status=404,code='NOT_FOUND')
        disposable=self.create('tasks',{'summary':'Attachment cascade','projectId':self.project['id'],
                    'parentTaskId':None,'url':None})
        child_path='/tasks/'+disposable['id']+'/attachments'
        attached, _=self.call('POST',child_path,body=body,headers={'Idempotency-Key':str(uuid4())},status=201)
        _, task_headers=self.call('GET','/tasks/'+disposable['id'])
        self.call('DELETE','/tasks/'+disposable['id'],headers={'If-Match':task_headers['ETag']},status=204)
        self.created.remove(('a','tasks',disposable['id']))
        self.call('GET',child_path+'/'+attached['id'],status=404,code='NOT_FOUND')

    def test_sync_cursors_are_durable_opaque_and_require_explicit_rescan(self):
        account=self.create('task-connections',{'providerId':'microsoft','remoteAccountId':str(uuid4()),
                    'name':'Personal','readable':True,'writable':True,'enabled':True})
        task_list=self.create('task-lists',{'connectionId':account['id'],'remoteListId':str(uuid4()),
                    'name':'Tasks','kind':'STANDARD','readable':True,'writable':True,'shared':False,
                    'owner':True,'present':True,'position':0})
        initial={'connectionId':account['id'],'listId':None,'mode':'INITIAL','cursor':None,
                 'lastObservedAt':None,'lastCompleteAt':None}
        discovery=self.create('task-sync-cursors',initial)
        replay, _=self.call('POST','/task-sync-cursors',body=initial,status=200)
        self.assertEqual(discovery['id'],replay['id'])
        self.call('POST','/task-sync-cursors',body={**initial,'mode':'RESCAN_REQUIRED'},status=409,code='CONFLICT')
        list_cursor=self.create('task-sync-cursors',{**initial,'listId':task_list['id']})
        self.call('GET','/task-sync-cursors/'+list_cursor['id'],owner='b',status=404,code='NOT_FOUND')
        listed, _=self.call('GET','/task-sync-cursors?'+urlencode({'connectionId':account['id'],'listId':task_list['id']}))
        self.assertEqual([list_cursor['id']],[item['id'] for item in listed['items']])
        path='/task-sync-cursors/'+list_cursor['id']
        _, headers=self.call('GET',path)
        self.call('PUT',path,body={'mode':'INCREMENTAL','cursor':None,'lastObservedAt':None,'lastCompleteAt':None},
                  headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        state='https://graph.example/delta?state=opaque%2Btoken%3D%3D'
        incremental={'mode':'INCREMENTAL','cursor':state,'lastObservedAt':'2026-10-26T08:00:00Z',
                     'lastCompleteAt':'2026-10-26T08:01:00Z'}
        saved, headers=self.call('PUT',path,body=incremental,headers={'If-Match':headers['ETag']})
        self.assertEqual(state,saved['cursor'])
        self.call('PUT',path,body=incremental,headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        self.call('DELETE','/task-lists/'+task_list['id'],
                  headers={'If-Match':self.call('GET','/task-lists/'+task_list['id'])[1]['ETag']},
                  status=409,code='CONFLICT')
        exported, _=self.call('GET','/data/export')
        self.assertNotIn('taskSyncCursors',exported)
        rescan, _=self.call('PUT',path,body={**incremental,'mode':'RESCAN_REQUIRED','cursor':None},
                            headers={'If-Match':headers['ETag']})
        self.assertEqual(('RESCAN_REQUIRED',None),(rescan['mode'],rescan['cursor']))

    def test_task_sync_preview_is_owner_scoped_and_preserves_conflicts(self):
        connection=self.create('task-connections',{'providerId':'google','remoteAccountId':str(uuid4()),
                    'name':'Preview','readable':True,'writable':True,'enabled':True})
        task_list=self.create('task-lists',{'connectionId':connection['id'],'remoteListId':str(uuid4()),
                    'name':'Preview','kind':'STANDARD','readable':True,'writable':True,'shared':False,
                    'owner':True,'present':True,'position':0})
        path='/task-connections/'+connection['id']
        _, headers=self.call('GET',path)
        field={'readable':True,'writable':True,'deletable':False,'note':None}
        capabilities={'version':1,'providerApiVersion':'test','fields':{name:field for name in
                      ('summary','status','completedAt')}}
        self.call('PUT',path+'/capabilities',body=capabilities,headers={'If-Match':headers['ETag']})
        ref={'providerId':'google','repositoryId':connection['remoteAccountId']+'/'+task_list['remoteListId'],
             'externalId':str(uuid4()),'externalUrl':None,'taskListId':task_list['id']}
        path='/tasks/'+self.task['id']
        _, headers=self.call('GET',path)
        _, headers=self.call('PUT',path+'/external-references',body=ref,headers={'If-Match':headers['ETag']})
        key={name:ref[name] for name in ('providerId','repositoryId','externalId')}
        baseline={'version':1,'capturedAt':'2026-10-26T10:01:00Z',
                  'fields':{'summary':'Agreed','status':'NOT_STARTED','completedAt':None}}
        source={'createdAt':None,'modifiedAt':None,'remoteEtag':None,'remoteRevision':None}
        _, headers=self.call('PUT',path+'/external-references/sync-state',body={**key,'baseline':baseline,'source':source},
                            headers={'If-Match':headers['ETag']})
        task,_=self.call('GET',path)
        self.call('PUT',path,body={'projectId':task['projectId'],'parentTaskId':task['parentTaskId'],
                  'summary':'Locally edited','url':task['url']},headers={'If-Match':headers['ETag']})
        observed={'operationId':str(uuid4()),**key,'deleted':False,
                  'fields':{'summary':'Remotely edited','status':'COMPLETED',
                            'completedAt':'2026-10-26T12:00:00Z','reminders':[]}}
        new={'operationId':str(uuid4()),**{**key,'externalId':str(uuid4())},
             'deleted':False,'fields':{'summary':'New provider task'}}
        request={'connectionId':connection['id'],'listId':task_list['id'],'sourceState':'HEALTHY',
                 'scanComplete':False,'items':[observed,new]}
        self.call('POST','/task-sync/preview',owner='b',body=request,status=404,code='NOT_FOUND')
        result,_=self.call('POST','/task-sync/preview',body=request)
        self.assertEqual(['CONFLICT','CREATE'],[item['status'] for item in result['items']])
        self.assertEqual({'summary':'CONFLICT','status':'REMOTE_ONLY','completedAt':'REMOTE_ONLY',
                          **{'reminders.'+kind:'UNSUPPORTED' for kind in ('ABSOLUTE','RELATIVE','LOCATION','CAR','MESSAGE')}},
                         {item['field']:item['outcome'] for item in result['items'][0]['decisions']})
        self.assertEqual(self.task['id'],result['items'][0]['taskId'])
        deleted={**observed,'deleted':True,'fields':{}}
        result,_=self.call('POST','/task-sync/preview',body={**request,'items':[deleted]})
        self.assertEqual('DELETE_DEFERRED',result['items'][0]['status'])
        self.create('task-sync-cursors',{'connectionId':connection['id'],'listId':task_list['id'],
                    'mode':'INCREMENTAL','cursor':'opaque-next-page','lastObservedAt':'2026-10-26T12:00:00Z',
                    'lastCompleteAt':'2026-10-26T12:00:00Z'})
        result,_=self.call('POST','/task-sync/preview',body={**request,'scanComplete':True,'items':[deleted]})
        self.assertEqual('DELETE_CONFLICT',result['items'][0]['status'])
        result,_=self.call('POST','/task-sync/preview',body={**request,'sourceState':'AUTH_EXPIRED','items':[observed]})
        self.assertEqual('DEFERRED',result['items'][0]['status'])
        unchanged,_=self.call('GET',path)
        self.assertEqual('Locally edited',unchanged['summary'])
        _, task_headers=self.call('GET',path)
        self.call('PUT',path+'/planning',body={'status':'IN_PROGRESS','scheduledDate':None,'completedAt':None},
                  headers={'If-Match':task_headers['ETag']})
        split={**observed,'fields':{'status':'NOT_STARTED','completedAt':'2026-10-26T12:00:00Z'}}
        result,_=self.call('POST','/task-sync/preview',body={**request,'items':[split]})
        self.assertEqual('CONFLICT',result['items'][0]['status'])
        self.assertEqual({'status':'CONFLICT','completedAt':'CONFLICT'},
                         {item['field']:item['outcome'] for item in result['items'][0]['decisions']})

    def test_initial_task_sync_import_replays_without_overwriting_local_edits(self):
        connection=self.create('task-connections',{'providerId':'google','remoteAccountId':str(uuid4()),
                    'name':'Import','readable':True,'writable':True,'enabled':True})
        task_list=self.create('task-lists',{'connectionId':connection['id'],'remoteListId':str(uuid4()),
                    'name':'Import','kind':'STANDARD','readable':True,'writable':True,'shared':False,
                    'owner':True,'present':True,'position':0})
        path='/task-connections/'+connection['id']
        _, headers=self.call('GET',path)
        field={'readable':True,'writable':False,'deletable':False,'note':None}
        capabilities={'version':1,'providerApiVersion':'test','fields':{name:field for name in
                      ('summary','status','completedAt','scheduledDate')}}
        self.call('PUT',path+'/capabilities',body=capabilities,headers={'If-Match':headers['ETag']})
        item={'operationId':str(uuid4()),'providerId':'google',
              'repositoryId':connection['remoteAccountId']+'/'+task_list['remoteListId'],
              'externalId':str(uuid4()),'deleted':False,
              'fields':{'summary':'Imported provider task','status':'NOT_STARTED','completedAt':None,
                        'scheduledDate':'2026-10-27','reminders':[]}}
        request={'connectionId':connection['id'],'listId':task_list['id'],'sourceState':'HEALTHY','item':item}
        self.call('POST','/task-sync/import',body=request,owner='b',status=404,code='NOT_FOUND')
        self.call('POST','/task-sync/import',body={**request,'sourceState':'AUTH_EXPIRED'},status=409,code='CONFLICT')
        created,headers=self.call('POST','/task-sync/import',body=request,status=201)
        self.created.append(('a','tasks',created['id']))
        self.assertEqual(task_list['id'],created['externalReferences'][0]['taskListId'])
        self.assertEqual({'summary':'Imported provider task','status':'NOT_STARTED',
                          'completedAt':None,'scheduledDate':'2026-10-27'},
                         created['externalReferences'][0]['baseline']['fields'])
        same,_=self.call('POST','/task-sync/import',body=request,status=201)
        self.assertEqual(created['id'],same['id'])
        task_path='/tasks/'+created['id']
        edited,edited_headers=self.call('PUT',task_path,body={'projectId':None,'parentTaskId':None,
                            'summary':'My edited title','url':None},headers={'If-Match':headers['ETag']})
        replay,_=self.call('POST','/task-sync/import',body={**request,'item':{**item,'operationId':str(uuid4())}},status=200)
        self.assertEqual(edited['summary'],replay['summary'])
        self.call('POST','/task-sync/import',body={**request,'item':{**item,'operationId':str(uuid4()),
                  'fields':{**item['fields'],'summary':'Remote edit'}}},status=409,code='CONFLICT')
        self.assertEqual('My edited title',self.call('GET',task_path)[0]['summary'])
        remote={**item,'operationId':str(uuid4()),'fields':{**item['fields'],
                'status':'COMPLETED','completedAt':'2026-10-26T12:00:00Z'}}
        apply={'connectionId':connection['id'],'listId':task_list['id'],'sourceState':'HEALTHY','item':remote}
        self.call('POST','/task-sync/apply',body=apply,headers={'If-Match':'"wrong"'},status=412,code='STALE_VERSION')
        updated,updated_headers=self.call('POST','/task-sync/apply',body=apply,
                                            headers={'If-Match':edited_headers['ETag']})
        self.assertEqual(('My edited title','COMPLETED','2026-10-26T12:00:00Z'),
                         (updated['summary'],updated['status'],updated['completedAt']))
        self.assertEqual('COMPLETED',updated['externalReferences'][0]['baseline']['fields']['status'])
        self.assertEqual('Imported provider task',updated['externalReferences'][0]['baseline']['fields']['summary'])
        replay,_=self.call('POST','/task-sync/apply',body=apply,headers={'If-Match':edited_headers['ETag']})
        self.assertEqual(updated['version'],replay['version'])
        conflicting={**apply,'item':{**remote,'operationId':str(uuid4()),
                     'fields':{**remote['fields'],'summary':'Conflicting remote title'}}}
        self.call('POST','/task-sync/apply',body=conflicting,headers={'If-Match':updated_headers['ETag']},
                  status=409,code='CONFLICT')
        self.assertEqual('My edited title',self.call('GET',task_path)[0]['summary'])
        export={'connectionId':connection['id'],'listId':task_list['id'],'taskId':created['id'],
                **{name:item[name] for name in ('providerId','repositoryId','externalId')}}
        self.call('POST','/task-sync/export-preview',body=export,owner='b',status=404,code='NOT_FOUND')
        outward,_=self.call('POST','/task-sync/export-preview',body=export)
        self.assertNotIn('summary',outward['writeFields'])
        self.assertIn({'field':'summary','reason':'NOT_WRITABLE'},outward['warnings'])
        _,connection_headers=self.call('GET','/task-connections/'+connection['id'])
        writable={**capabilities,'fields':{**capabilities['fields'],'summary':
                  {**field,'writable':True}}}
        self.call('PUT','/task-connections/'+connection['id']+'/capabilities',body=writable,
                  headers={'If-Match':connection_headers['ETag']})
        outward,_=self.call('POST','/task-sync/export-preview',body=export)
        self.assertEqual('My edited title',outward['writeFields']['summary'])
        self.assertEqual(updated_headers['ETag'],outward['taskEtag'])
        _,latest_headers=self.call('GET',task_path)
        self.call('DELETE',task_path,headers={'If-Match':latest_headers['ETag']},status=204)
        self.created.remove(('a','tasks',created['id']))
        self.call('POST','/task-sync/import',body={**request,'item':{**item,'operationId':str(uuid4())}},
                  status=409,code='CONFLICT')

    def test_provider_recurrence_masks_preserve_unobserved_history(self):
        connection=self.create('task-connections',{'providerId':'fixture','remoteAccountId':str(uuid4()),
                    'name':'Series-only provider','readable':True,'writable':True,'enabled':True})
        task_list=self.create('task-lists',{'connectionId':connection['id'],'remoteListId':str(uuid4()),'name':'Series list',
                    'kind':'STANDARD','readable':True,'writable':True,'shared':False,'owner':True,'present':True,'position':0})
        cp='/task-connections/'+connection['id'];field={'readable':True,'writable':True,'deletable':True,'note':None}
        caps={'version':1,'providerApiVersion':'fixture-v1','fields':{'summary':field,'recurrence.series':field}}
        self.call('PUT',cp+'/capabilities',body=caps,headers={'If-Match':self.call('GET',cp)[1]['ETag']})
        series={'rule':'FREQ=WEEKLY;BYDAY=MO','end':'COUNT','until':None,'count':8}
        history={'original':{'kind':'DATE','date':'2026-10-26'},'movedTo':None,'state':'COMPLETED','completedAt':'2026-10-26T12:00:00Z'}
        path='/tasks/'+self.task['id'];original={'series':series,'occurrences':[history]}
        _,headers=self.call('PUT',path+'/recurrence',body=original,headers={'If-Match':self.call('GET',path)[1]['ETag']})
        key={'providerId':'fixture','repositoryId':connection['remoteAccountId']+'/'+task_list['remoteListId'],'externalId':str(uuid4())}
        reference={**key,'externalUrl':None,'taskListId':task_list['id'],
                   'baseline':{'version':1,'capturedAt':'2026-10-28T10:00:00Z','fields':{'recurrence':original}}}
        _,headers=self.call('PUT',path+'/external-references',body=reference,headers={'If-Match':headers['ETag']})
        skipped={'original':{'kind':'DATE','date':'2026-11-02'},'movedTo':None,'state':'SKIPPED','completedAt':None}
        _,headers=self.call('PUT',path+'/occurrences',body={'occurrences':[history,skipped]},headers={'If-Match':headers['ETag']})
        base={'connectionId':connection['id'],'listId':task_list['id'],'sourceState':'HEALTHY'}
        item={**key,'operationId':str(uuid4()),'deleted':False,'fields':{'recurrence':{'series':{**series,'count':12}}}}
        preview,_=self.call('POST','/task-sync/preview',body={**base,'scanComplete':False,'items':[item]})
        self.assertEqual('UPDATE',preview['items'][0]['status']);self.assertEqual('recurrence.series',preview['items'][0]['decisions'][0]['field'])
        request={**base,'item':item}
        self.call('POST','/task-sync/apply',owner='b',body=request,headers={'If-Match':headers['ETag']},status=404,code='NOT_FOUND')
        self.call('POST','/task-sync/apply',owner='read',body=request,headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        updated,updated_headers=self.call('POST','/task-sync/apply',body=request,headers={'If-Match':headers['ETag']})
        self.assertEqual({'series':{**series,'count':12},'occurrences':[history,skipped]},updated['recurrence'])
        replay,_=self.call('POST','/task-sync/apply',body=request,headers={'If-Match':headers['ETag']});self.assertEqual(updated['version'],replay['version'])
        changed={**updated['recurrence'],'series':{**series,'count':20}}
        _,current_headers=self.call('PUT',path+'/recurrence',body=changed,headers={'If-Match':updated_headers['ETag']})
        outbound={'connectionId':connection['id'],'listId':task_list['id'],'taskId':self.task['id'],**key}
        exported,_=self.call('POST','/task-sync/export-preview',body=outbound)
        self.assertEqual({'recurrence':{'series':changed['series']}},exported['writeFields'])
        conflict={**item,'operationId':str(uuid4()),'fields':{'recurrence':{'series':{**series,'count':24}}}}
        self.call('POST','/task-sync/apply',body={**base,'item':conflict},headers={'If-Match':current_headers['ETag']},status=409,code='CONFLICT')
        _,headers=self.call('PUT',path+'/recurrence',body={'series':{**series,'count':12},'occurrences':[history]},headers={'If-Match':current_headers['ETag']})
        clear={**item,'operationId':str(uuid4()),'fields':{'recurrence':{'series':None,'occurrences':[]}}}
        preview,_=self.call('POST','/task-sync/preview',body={**base,'scanComplete':False,'items':[clear]})
        self.assertEqual('CONFLICT',preview['items'][0]['status']);self.assertIn('INCOMPLETE_GROUP',[d['outcome'] for d in preview['items'][0]['decisions']])
        self.call('POST','/task-sync/apply',body={**base,'item':clear},headers={'If-Match':headers['ETag']},status=409,code='CONFLICT')
        empty={'series':None,'occurrences':[]}
        _,headers=self.call('PUT',path+'/recurrence',body=empty,headers={'If-Match':headers['ETag']})
        exported,_=self.call('POST','/task-sync/export-preview',body=outbound)
        self.assertEqual({},exported['writeFields']);self.assertIn('INCOMPLETE_GROUP',[w['reason'] for w in exported['warnings']])
        # A complete aggregate declaration can explicitly observe and clear both fields.
        caps['fields']={'summary':field,'recurrence':field}
        self.call('PUT',cp+'/capabilities',body=caps,headers={'If-Match':self.call('GET',cp)[1]['ETag']})
        _,headers=self.call('PUT',path+'/recurrence',body={'series':{**series,'count':12},'occurrences':[history]},headers={'If-Match':headers['ETag']})
        cleared,_=self.call('POST','/task-sync/apply',body={**base,'item':{**clear,'operationId':str(uuid4())}},headers={'If-Match':headers['ETag']})
        self.assertEqual(empty,cleared['recurrence'])
        initial={**item,'externalId':str(uuid4()),'operationId':str(uuid4()),'fields':{'summary':'Series import','recurrence':{'series':series}}}
        created,created_headers=self.call('POST','/task-sync/import',body={**base,'item':initial},status=201);self.created.append(('a','tasks',created['id']))
        self.assertEqual({'series':series},created['externalReferences'][0]['baseline']['fields']['recurrence'])
        # Older loosely typed snapshots remain stored, but null history is never an observed empty array.
        legacy={**key,'externalId':initial['externalId'],'externalUrl':None,'taskListId':task_list['id'],
                'baseline':{'version':1,'capturedAt':'2026-10-28T10:00:00Z','fields':{'recurrence':{'series':series,'occurrences':None}}}}
        created_path='/tasks/'+created['id']
        _,created_headers=self.call('PUT',created_path+'/external-references',body=legacy,headers={'If-Match':created_headers['ETag']})
        self.call('PUT',created_path+'/recurrence',body=empty,headers={'If-Match':created_headers['ETag']})
        exported,_=self.call('POST','/task-sync/export-preview',body={**outbound,'taskId':created['id'],'externalId':initial['externalId']})
        self.assertEqual({},exported['writeFields']);self.assertIn('INCOMPLETE_GROUP',[w['reason'] for w in exported['warnings']])
        self.assertIsNone(self.call('GET',created_path)[0]['externalReferences'][0]['baseline']['fields']['recurrence']['occurrences'])
        no_rule={**item,'externalId':str(uuid4()),'operationId':str(uuid4()),'fields':{'summary':'Missing rule','recurrence':{'occurrences':[history]}}}
        preview,_=self.call('POST','/task-sync/preview',body={**base,'scanComplete':False,'items':[no_rule]})
        self.assertEqual('INCOMPLETE',preview['items'][0]['status']);self.assertEqual('RECURRENCE_SERIES_REQUIRED',preview['items'][0]['reason'])
        self.call('POST','/task-sync/import',body={**base,'item':no_rule},status=422,code='VALIDATION')

    def test_full_provider_title_survives_sync_legacy_edits_and_transfer(self):
        title='Google title '+('T'*1011) # Exactly 1,024 characters; no truncation.
        self.assertEqual(1024,len(title))
        connection=self.create('task-connections',{'providerId':'fixture','remoteAccountId':str(uuid4()),
                    'name':'Long titles','readable':True,'writable':True,'enabled':True})
        task_list=self.create('task-lists',{'connectionId':connection['id'],'remoteListId':'list',
                    'name':'Long titles','kind':'STANDARD','readable':True,'writable':True,'shared':False,
                    'owner':True,'present':True,'position':0})
        cp='/task-connections/'+connection['id']
        self.call('PUT',cp+'/capabilities',body={'version':1,'providerApiVersion':'fixture-v1',
                  'fields':{'summary':{'readable':True,'writable':True,'deletable':False,'note':None}}},
                  headers={'If-Match':self.call('GET',cp)[1]['ETag']})
        key={'providerId':'fixture','repositoryId':connection['remoteAccountId']+'/list','externalId':str(uuid4())}
        item={**key,'operationId':str(uuid4()),'deleted':False,'fields':{'summary':title}}
        base={'connectionId':connection['id'],'listId':task_list['id'],'sourceState':'HEALTHY'}
        task,headers=self.call('POST','/task-sync/import',body={**base,'item':item},status=201)
        self.created.append(('a','tasks',task['id']))
        self.assertEqual(title,task['summary'])
        path='/tasks/'+task['id']
        revised='R'+title[1:]
        replacement={'projectId':None,'parentTaskId':None,'summary':revised,'url':None}
        task,headers=self.call('PUT',path,body=replacement,headers={'If-Match':headers['ETag']})
        self.assertEqual(revised,task['summary'])
        self.call('PUT',path,body={**replacement,'summary':revised+'X'},headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        proposal,_=self.call('POST','/task-sync/export-preview',body={'connectionId':connection['id'],'listId':task_list['id'],'taskId':task['id'],**key})
        self.assertEqual({'summary':revised},proposal['writeFields'])
        exported,_=self.call('GET','/data/export')
        imported,_=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        kinds={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities',
               'WORK_SESSION':'work-sessions','TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists'}
        mappings={row['sourceId']:row['id'] for row in imported['ids']}
        for row in imported['ids']:
            if row['entityType'] in kinds:
                self.created.append(('b',kinds[row['entityType']],row['id']))
        copied,_=self.call('GET','/tasks/'+mappings[task['id']],owner='b')
        self.assertEqual(revised,copied['summary'])
        self.assertEqual(title,copied['externalReferences'][0]['baseline']['fields']['summary'])

    def test_read_only_source_links_preserve_other_accounts_and_local_resources(self):
        accounts=[]
        links=[{'id':str(uuid4()),'kind':'LOCAL','url':'https://example.test/local',
                'title':'Local link','providerId':None,'remoteId':None}]
        for index in range(2):
            connection=self.create('task-connections',{'providerId':'fixture','remoteAccountId':str(uuid4()),
                        'name':'Source account','readable':True,'writable':True,'enabled':True})
            task_list=self.create('task-lists',{'connectionId':connection['id'],'remoteListId':'list',
                        'name':'Source list','kind':'STANDARD','readable':True,'writable':True,'shared':False,
                        'owner':True,'present':True,'position':0})
            cp='/task-connections/'+connection['id']
            self.call('PUT',cp+'/capabilities',body={'version':1,'providerApiVersion':'fixture-v1',
                      'fields':{'metadata.links':{'readable':True,'writable':False,'deletable':False,'note':'Output-only source'}}},
                      headers={'If-Match':self.call('GET',cp)[1]['ETag']})
            key={'providerId':'fixture','repositoryId':connection['remoteAccountId']+'/list','externalId':'same-task-id'}
            accounts.append((connection,task_list,key))
            links.append({'id':str(uuid4()),'kind':'PROVIDER_SOURCE','url':'https://example.test/account-'+str(index),
                          'title':'Source','providerId':'fixture','remoteId':'same-source-id'})
        path='/tasks/'+self.task['id']
        self.call('PUT',path+'/metadata',body={'tags':[],'categories':[],'links':links},
                  headers={'If-Match':self.call('GET',path)[1]['ETag']})
        for index,(connection,task_list,key) in enumerate(accounts):
            reference={**key,'externalUrl':None,'taskListId':task_list['id'],
                       'baseline':{'version':1,'capturedAt':'2026-10-29T02:00:00Z',
                                   'fields':{'metadata':{'links':[links[index+1]]}}}}
            self.call('PUT',path+'/external-references',body=reference,headers={'If-Match':self.call('GET',path)[1]['ETag']})
        before,headers=self.call('GET',path)
        for index,(connection,task_list,key) in enumerate(accounts):
            base={'connectionId':connection['id'],'listId':task_list['id'],'sourceState':'HEALTHY'}
            item={**key,'operationId':str(uuid4()),'deleted':False,'fields':{'metadata':{'links':[links[index+1]]}}}
            preview,_=self.call('POST','/task-sync/preview',body={**base,'scanComplete':False,'items':[item]})
            self.assertEqual('KEEP_LOCAL',preview['items'][0]['status'])
            item={**item,'fields':{'metadata':{'links':[{**links[index+1],'title':'Changed source'}]}}}
            preview,_=self.call('POST','/task-sync/preview',body={**base,'scanComplete':False,'items':[item]})
            self.assertEqual('CONFLICT',preview['items'][0]['status'])
            self.call('POST','/task-sync/apply',body={**base,'item':item},headers={'If-Match':headers['ETag']},status=409,code='CONFLICT')
            outward,_=self.call('POST','/task-sync/export-preview',body={'connectionId':connection['id'],'listId':task_list['id'],'taskId':self.task['id'],**key})
            self.assertNotIn('links',outward['writeFields'].get('metadata',{}))
            self.assertIn({'field':'metadata.links','reason':'NOT_WRITABLE'},outward['warnings'])
            after,after_headers=self.call('GET',path)
            self.assertEqual(before,after)
            self.assertEqual(headers['ETag'],after_headers['ETag'])

    def test_provider_metadata_components_preserve_unobserved_values(self):
        connection=self.create('task-connections',{'providerId':'microsoft','remoteAccountId':str(uuid4()),
                    'name':'Partial metadata','readable':True,'writable':True,'enabled':True})
        task_list=self.create('task-lists',{'connectionId':connection['id'],'remoteListId':str(uuid4()),
                    'name':'Partial metadata','kind':'STANDARD','readable':True,'writable':True,'shared':False,
                    'owner':True,'present':True,'position':0})
        cp='/task-connections/'+connection['id']
        field={'readable':True,'writable':True,'deletable':True,'note':None}
        self.call('PUT',cp+'/capabilities',body={'version':1,'providerApiVersion':'graph-v1.0',
                  'fields':{'summary':field,'metadata.categories':field}},
                  headers={'If-Match':self.call('GET',cp)[1]['ETag']})
        path='/tasks/'+self.task['id']
        metadata={'tags':['Keep Apple tag'],'categories':['Before'],'links':[
                  {'id':str(uuid4()),'kind':'LOCAL','url':'https://example.test/local',
                   'title':'Keep local link','providerId':None,'remoteId':None}]}
        _,headers=self.call('PUT',path+'/metadata',body=metadata,
                            headers={'If-Match':self.call('GET',path)[1]['ETag']})
        key={'providerId':'microsoft','repositoryId':connection['remoteAccountId']+'/'+task_list['remoteListId'],
             'externalId':str(uuid4())}
        reference={**key,'externalUrl':None,'taskListId':task_list['id'],
                   'baseline':{'version':1,'capturedAt':'2026-10-28T10:00:00Z',
                               'fields':{'metadata':{'categories':['Before']}}}}
        _,headers=self.call('PUT',path+'/external-references',body=reference,headers={'If-Match':headers['ETag']})
        item={**key,'operationId':str(uuid4()),'deleted':False,'fields':{'metadata':{'categories':['After'],'tags':[]}}}
        base={'connectionId':connection['id'],'listId':task_list['id'],'sourceState':'HEALTHY'}
        preview,_=self.call('POST','/task-sync/preview',body={**base,'scanComplete':True,'items':[item]})
        self.assertEqual('UPDATE',preview['items'][0]['status'])
        self.assertEqual({'metadata.categories':'REMOTE_ONLY','metadata.tags':'UNSUPPORTED'},
                         {row['field']:row['outcome'] for row in preview['items'][0]['decisions']})
        request={**base,'item':item}
        self.call('POST','/task-sync/apply',body=request,owner='b',headers={'If-Match':headers['ETag']},status=404,code='NOT_FOUND')
        self.call('POST','/task-sync/apply',body=request,owner='read',headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        updated,updated_headers=self.call('POST','/task-sync/apply',body=request,headers={'If-Match':headers['ETag']})
        self.assertEqual({**metadata,'categories':['After']},updated['metadata'])
        replay,_=self.call('POST','/task-sync/apply',body=request,headers={'If-Match':headers['ETag']})
        self.assertEqual(updated['version'],replay['version'])
        changed={**updated['metadata'],'categories':['Local category']}
        _,current_headers=self.call('PUT',path+'/metadata',body=changed,headers={'If-Match':updated_headers['ETag']})
        outward,_=self.call('POST','/task-sync/export-preview',body={'connectionId':connection['id'],'listId':task_list['id'],'taskId':self.task['id'],**key})
        self.assertEqual({'metadata':{'categories':['Local category']}},outward['writeFields'])
        conflict={**item,'operationId':str(uuid4()),'fields':{'metadata':{'categories':['Competing remote category']}}}
        self.call('POST','/task-sync/apply',body={**base,'item':conflict},headers={'If-Match':current_headers['ETag']},status=409,code='CONFLICT')
        self.assertEqual(changed,self.call('GET',path)[0]['metadata'])
        imported_item={**key,'externalId':str(uuid4()),'operationId':str(uuid4()),'deleted':False,
                       'fields':{'summary':'New metadata task','metadata':{'categories':['Z','A']}}}
        created,_=self.call('POST','/task-sync/import',body={**base,'item':imported_item},status=201)
        self.created.append(('a','tasks',created['id']))
        self.assertEqual({'tags':[],'categories':['A','Z'],'links':[]},created['metadata'])
        same,_=self.call('POST','/task-sync/import',body={**base,'item':{**imported_item,
                  'operationId':str(uuid4()),'fields':{'summary':'New metadata task','metadata':{'categories':['A','Z']}}}})
        self.assertEqual(created['id'],same['id'])

    def test_provider_reminder_kinds_preserve_unobserved_triggers(self):
        connection=self.create('task-connections',{'providerId':'microsoft','remoteAccountId':str(uuid4()),
                    'name':'Partial alerts','readable':True,'writable':True,'enabled':True})
        task_list=self.create('task-lists',{'connectionId':connection['id'],'remoteListId':str(uuid4()),
                    'name':'Partial alerts','kind':'STANDARD','readable':True,'writable':True,'shared':False,
                    'owner':True,'present':True,'position':0})
        cp='/task-connections/'+connection['id']
        field={'readable':True,'writable':True,'deletable':True,'note':None}
        caps={'version':1,'providerApiVersion':'graph-v1.0','fields':{'summary':field,'reminders.ABSOLUTE':field}}
        self.call('PUT',cp+'/capabilities',body=caps,headers={'If-Match':self.call('GET',cp)[1]['ETag']})
        path='/tasks/'+self.task['id']
        absolute={'id':str(uuid4()),'kind':'ABSOLUTE','at':{'kind':'DATE_TIME','date':'2026-10-29','time':'09:00','timeZone':'Europe/Oslo'}}
        retained=[{'id':str(uuid4()),'kind':'LOCATION','latitude':63,'longitude':10,'radiusMeters':100,'transition':'ARRIVE'},
                  {'id':str(uuid4()),'kind':'RELATIVE','anchor':'DUE','offsetMinutes':-30},
                  {'id':str(uuid4()),'kind':'CAR','event':'CONNECT'},
                  {'id':str(uuid4()),'kind':'MESSAGE','contactKey':'local-contact'}]
        _,headers=self.call('PUT',path+'/reminders',body={'reminders':[absolute,*retained]},headers={'If-Match':self.call('GET',path)[1]['ETag']})
        key={'providerId':'microsoft','repositoryId':connection['remoteAccountId']+'/'+task_list['remoteListId'],'externalId':str(uuid4())}
        reference={**key,'externalUrl':None,'taskListId':task_list['id'],
                   'baseline':{'version':1,'capturedAt':'2026-10-28T10:00:00Z','fields':{'reminders':[absolute,*retained]}}}
        _,headers=self.call('PUT',path+'/external-references',body=reference,headers={'If-Match':headers['ETag']})
        base={'connectionId':connection['id'],'listId':task_list['id'],'sourceState':'HEALTHY'}
        item={**key,'operationId':str(uuid4()),'deleted':False,'fields':{'reminders':{'ABSOLUTE':[],'LOCATION':[]}}}
        preview,_=self.call('POST','/task-sync/preview',body={**base,'scanComplete':False,'items':[item]})
        self.assertEqual('UPDATE',preview['items'][0]['status'])
        self.assertEqual({'reminders.ABSOLUTE':'REMOTE_ONLY','reminders.LOCATION':'UNSUPPORTED'},
                         {row['field']:row['outcome'] for row in preview['items'][0]['decisions']})
        request={**base,'item':item}
        self.call('POST','/task-sync/apply',body=request,owner='b',headers={'If-Match':headers['ETag']},status=404,code='NOT_FOUND')
        self.call('POST','/task-sync/apply',body=request,owner='read',headers={'If-Match':headers['ETag']},status=403,code='FORBIDDEN')
        updated,updated_headers=self.call('POST','/task-sync/apply',body=request,headers={'If-Match':headers['ETag']})
        self.assertEqual(retained,updated['reminders'])
        replay,_=self.call('POST','/task-sync/apply',body=request,headers={'If-Match':headers['ETag']})
        self.assertEqual(updated['version'],replay['version'])
        baseline=updated['externalReferences'][0]['baseline']['fields']['reminders']
        self.assertEqual([],baseline['ABSOLUTE'])
        self.assertEqual([retained[0]],baseline['LOCATION'])
        _,current_headers=self.call('PUT',path+'/reminders',body={'reminders':[absolute,*retained]},headers={'If-Match':updated_headers['ETag']})
        export={'connectionId':connection['id'],'listId':task_list['id'],'taskId':self.task['id'],**key}
        outward,_=self.call('POST','/task-sync/export-preview',body=export)
        self.assertEqual({'reminders':{'ABSOLUTE':[absolute]}},outward['writeFields'])
        conflicting={**absolute,'at':{**absolute['at'],'time':'10:00'}}
        conflict={**item,'operationId':str(uuid4()),'fields':{'reminders':{'ABSOLUTE':[conflicting]}}}
        self.call('POST','/task-sync/apply',body={**base,'item':conflict},headers={'If-Match':current_headers['ETag']},status=409,code='CONFLICT')
        # Initial partial import creates only readable trigger kinds, with a sparse baseline.
        imported_item={**key,'externalId':str(uuid4()),'operationId':str(uuid4()),'deleted':False,
                       'fields':{'summary':'Timed reminder import','reminders':{'ABSOLUTE':[absolute],'CAR':[retained[2]]}}}
        created,_=self.call('POST','/task-sync/import',body={**base,'item':imported_item},status=201)
        self.created.append(('a','tasks',created['id']))
        self.assertEqual([absolute],created['reminders'])
        self.assertEqual({'ABSOLUTE':[absolute]},created['externalReferences'][0]['baseline']['fields']['reminders'])
        same,_=self.call('POST','/task-sync/import',body={**base,'item':{**imported_item,'operationId':str(uuid4())}})
        self.assertEqual(created['id'],same['id'])
        # Aggregate capabilities continue accepting full arrays. Explicit kind-level
        # declarations override that fallback, even for an empty full-array input.
        caps['fields']={'reminders':field,'reminders.CAR':{**field,'readable':False,'writable':False,'deletable':False}}
        self.call('PUT',cp+'/capabilities',body=caps,headers={'If-Match':self.call('GET',cp)[1]['ETag']})
        # Restore local absolute state to its baseline before clearing all readable kinds.
        _,reset_headers=self.call('PUT',path+'/reminders',body={'reminders':retained},headers={'If-Match':current_headers['ETag']})
        clear={**item,'operationId':str(uuid4()),'fields':{'reminders':[]}}
        cleared,_=self.call('POST','/task-sync/apply',body={**base,'item':clear},headers={'If-Match':reset_headers['ETag']})
        self.assertEqual([retained[2]],cleared['reminders'])

    def test_provider_subtasks_import_under_an_unassigned_parent(self):
        connection=self.create('task-connections',{'providerId':'google','remoteAccountId':str(uuid4()),
                    'name':'Hierarchy','readable':True,'writable':True,'enabled':True})
        task_list=self.create('task-lists',{'connectionId':connection['id'],'remoteListId':str(uuid4()),
                    'name':'Hierarchy','kind':'STANDARD','readable':True,'writable':True,'shared':False,
                    'owner':True,'present':True,'position':0})
        field={'readable':True,'writable':True,'deletable':False,'note':None}
        path='/task-connections/'+connection['id']
        _,headers=self.call('GET',path)
        capabilities={'version':1,'providerApiVersion':'test','fields':{name:field for name in
                      ('summary','parentTaskId','siblingOrder')}}
        self.call('PUT',path+'/capabilities',body=capabilities,headers={'If-Match':headers['ETag']})
        key={'providerId':'google','repositoryId':connection['remoteAccountId']+'/'+task_list['remoteListId']}
        parent_item={'operationId':str(uuid4()),**key,'externalId':str(uuid4()),'deleted':False,
                     'fields':{'summary':'Remote parent'}}
        base={'connectionId':connection['id'],'listId':task_list['id'],'sourceState':'HEALTHY'}
        parent,_=self.call('POST','/task-sync/import',body={**base,'item':parent_item},status=201)
        self.created.append(('a','tasks',parent['id']))
        child_item={'operationId':str(uuid4()),**key,'externalId':str(uuid4()),'deleted':False,
                    'fields':{'summary':'Remote child','parentTaskId':parent['id'],'siblingOrder':2}}
        child,child_headers=self.call('POST','/task-sync/import',body={**base,'item':child_item},status=201)
        self.created.append(('a','tasks',child['id']))
        self.assertIsNone(child['projectId'])
        self.assertEqual((parent['id'],2),(child['parentTaskId'],child['siblingOrder']))
        self.assertEqual(parent['id'],child['externalReferences'][0]['baseline']['fields']['parentTaskId'])
        replay,_=self.call('POST','/task-sync/import',body={**base,'item':{**child_item,
                           'operationId':str(uuid4())}},status=200)
        self.assertEqual(child['id'],replay['id'])
        self.call('POST','/task-sync/import',body={**base,'item':{**child_item,
                  'operationId':str(uuid4()),'fields':{**child_item['fields'],'parentTaskId':str(uuid4())}}},
                  status=409,code='CONFLICT')
        second_item={**parent_item,'operationId':str(uuid4()),'externalId':str(uuid4()),
                     'fields':{'summary':'Second provider parent'}}
        second,_=self.call('POST','/task-sync/import',body={**base,'item':second_item},status=201)
        self.created.append(('a','tasks',second['id']))
        moved={**child_item,'operationId':str(uuid4()),'fields':{'parentTaskId':second['id'],'siblingOrder':3}}
        updated,_=self.call('POST','/task-sync/apply',body={**base,'item':moved},
                            headers={'If-Match':child_headers['ETag']})
        self.assertEqual((second['id'],3),(updated['parentTaskId'],updated['siblingOrder']))
        self.created.remove(('a','tasks',child['id']))
        self.created.append(('a','tasks',child['id']))

    def test_external_task_list_link_is_owned_guarded_and_remapped(self):
        account=self.create('task-connections',{'providerId':'google','remoteAccountId':str(uuid4()),
                    'name':'Personal','readable':True,'writable':True,'enabled':True})
        task_list=self.create('task-lists',{'connectionId':account['id'],'remoteListId':str(uuid4()),
                    'name':'Tasks','kind':'STANDARD','readable':True,'writable':True,'shared':False,
                    'owner':True,'present':True,'position':0})
        ref={'providerId':'google','repositoryId':account['remoteAccountId']+'/'+task_list['remoteListId'],
             'externalId':str(uuid4()),'externalUrl':None,'taskListId':task_list['id'],
             'assignment':{'assigneeId':'person-1','assigneeName':'Alex','sourceId':'document-1',
                           'sourceUrl':'https://example.test/documents/1','writable':False}}
        path='/tasks/'+self.task['id']
        _, headers=self.call('GET',path)
        self.call('PUT',path+'/external-references',body={**ref,'providerId':'microsoft'},
                  headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        self.call('PUT',path+'/external-references',body={**ref,'taskListId':str(uuid4())},
                  headers={'If-Match':headers['ETag']},status=404,code='NOT_FOUND')
        linked, headers=self.call('PUT',path+'/external-references',body=ref,
                                  headers={'If-Match':headers['ETag']})
        self.assertEqual(task_list['id'],linked['externalReferences'][0]['taskListId'])
        self.assertIsNone(linked['syncListId'], 'A connector reference alone is not an Internet account subscription')
        self.assertEqual(ref['assignment'],linked['externalReferences'][0]['assignment'])
        self.assertIsNone(linked['url'])
        self.call('DELETE','/task-lists/'+task_list['id'],
                  headers={'If-Match':self.call('GET','/task-lists/'+task_list['id'])[1]['ETag']},
                  status=409,code='CONFLICT')
        legacy={key:ref[key] for key in ('providerId','repositoryId','externalId','externalUrl')}
        linked, headers=self.call('PUT',path+'/external-references',body=legacy,
                                  headers={'If-Match':headers['ETag']})
        self.assertEqual(task_list['id'],linked['externalReferences'][0]['taskListId'])
        self.assertEqual(ref['assignment'],linked['externalReferences'][0]['assignment'])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        kinds={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities',
               'WORK_SESSION':'work-sessions','TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists'}
        mappings={item['sourceId']:item['id'] for item in imported['ids']}
        for item in imported['ids']:
            if item['entityType'] in kinds:
                self.created.append(('b',kinds[item['entityType']],item['id']))
        copied, _=self.call('GET','/tasks/'+mappings[self.task['id']],owner='b')
        self.assertEqual(mappings[task_list['id']],copied['externalReferences'][0]['taskListId'])
        self.assertEqual(ref['assignment'],copied['externalReferences'][0]['assignment'])
        assignment_input={key:ref[key] for key in ('providerId','repositoryId','externalId')}
        assignment_input['assignment']=None
        cleared, _=self.call('PUT',path+'/external-references/assignment',body=assignment_input,
                             headers={'If-Match':headers['ETag']})
        self.assertNotIn('assignment',cleared['externalReferences'][0])
        self.call('GET','/task-lists/'+task_list['id'],owner='b',status=404,code='NOT_FOUND')

    def test_task_sibling_order_survives_legacy_writes_and_transfer(self):
        path='/tasks/'+self.task['id']
        original, headers=self.call('GET',path)
        self.assertEqual(0,original['siblingOrder'])
        self.call('PUT',path+'/order',body={'siblingOrder':-1},headers={'If-Match':headers['ETag']},
                  status=422,code='VALIDATION')
        ordered, headers=self.call('PUT',path+'/order',body={'siblingOrder':12},
                                  headers={'If-Match':headers['ETag']})
        self.assertEqual(12,ordered['siblingOrder'])
        self.call('PUT',path+'/order',body={'siblingOrder':2},headers={'If-Match':'"wrong"'},
                  status=412,code='STALE_VERSION')
        legacy={'projectId':ordered['projectId'],'parentTaskId':ordered['parentTaskId'],
                'summary':self.prefix+' ordered','url':None}
        updated, _=self.call('PUT',path,body=legacy,headers={'If-Match':headers['ETag']})
        self.assertEqual(12,updated['siblingOrder'])
        created=self.create('tasks',{'projectId':self.project['id'],'parentTaskId':None,
                    'summary':self.prefix+' created in order','url':None,'siblingOrder':3})
        self.assertEqual(3,created['siblingOrder'])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        kinds={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities',
               'WORK_SESSION':'work-sessions','TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists'}
        mappings={item['sourceId']:item['id'] for item in imported['ids']}
        for item in imported['ids']:
            if item['entityType'] in kinds:
                self.created.append(('b',kinds[item['entityType']],item['id']))
        copied, _=self.call('GET','/tasks/'+mappings[self.task['id']],owner='b')
        self.assertEqual(12,copied['siblingOrder'])

    def test_versioned_provider_data_survives_legacy_edits_and_can_be_cleared(self):
        identity={'providerId':'google','repositoryId':str(uuid4()),'externalId':str(uuid4())}
        envelope={'namespace':'google.tasks','version':2,'payload':{'future':{'nested':[1,True,None]},'opaque':'keep'}}
        path='/tasks/'+self.task['id']
        _, headers=self.call('GET',path)
        linked, headers=self.call('PUT',path+'/external-references',body={**identity,'externalUrl':None,'providerData':envelope},
                                  headers={'If-Match':headers['ETag']})
        self.assertEqual(envelope,linked['externalReferences'][0]['providerData'])
        self.call('PUT',path+'/external-references/provider-data',body={**identity,'providerData':{**envelope,'namespace':'microsoft.graph'}},
                  headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        self.call('PUT',path+'/external-references/provider-data',body={**identity,'providerData':{**envelope,'payload':{'nested':{'refresh_token':'secret'}}}},
                  headers={'If-Match':headers['ETag']},status=422,code='VALIDATION')
        linked, headers=self.call('PUT',path+'/external-references',body={**identity,'externalUrl':None},
                                  headers={'If-Match':headers['ETag']})
        self.assertEqual(envelope,linked['externalReferences'][0]['providerData'])
        source={'createdAt':'2026-10-01T00:00:00Z','modifiedAt':None,'remoteEtag':'"opaque"','remoteRevision':None}
        linked, headers=self.call('PUT',path+'/external-references/source',body={**identity,'source':source},
                                  headers={'If-Match':headers['ETag']})
        self.assertEqual(envelope,linked['externalReferences'][0]['providerData'])
        exported, _=self.call('GET','/data/export')
        imported, _=self.call('POST','/data/import',owner='b',body=exported,headers=self.key(),status=201)
        kinds={'CLIENT':'clients','PROJECT':'projects','TASK':'tasks','LABEL':'labels','ACTIVITY':'activities',
               'WORK_SESSION':'work-sessions','TASK_CONNECTION':'task-connections','TASK_LIST':'task-lists'}
        mappings={item['sourceId']:item['id'] for item in imported['ids']}
        for item in imported['ids']:
            if item['entityType'] in kinds:
                self.created.append(('b',kinds[item['entityType']],item['id']))
        copied, _=self.call('GET','/tasks/'+mappings[self.task['id']],owner='b')
        self.assertEqual(envelope,copied['externalReferences'][0]['providerData'])
        cleared, _=self.call('PUT',path+'/external-references/provider-data',body={**identity,'providerData':None},
                             headers={'If-Match':headers['ETag']})
        self.assertNotIn('providerData',cleared['externalReferences'][0])

    def test_provider_identity_is_unique_per_owner_and_history_survives_unlink(self):
        reference = {'providerId': 'jira', 'repositoryId': 'https://jira.invalid',
                     'externalId': str(uuid4()), 'externalUrl': None}
        other = self.create('tasks', {'projectId': None, 'parentTaskId': None,
                                     'summary': self.prefix, 'url': None}, owner='b')
        for owner, task in [('a', self.task), ('b', other)]:
            linked, _ = self.call('PUT', f'/tasks/{task["id"]}/external-references', owner=owner,
                                  body=reference, headers={'If-Match': self.call('GET', '/tasks/' + task['id'], owner=owner)[1]['ETag']})
            query = urlencode({k: reference[k] for k in ['providerId', 'repositoryId', 'externalId']})
            found, _ = self.call('GET', '/tasks/by-external-reference?' + query, owner=owner)
            self.assertEqual(linked['id'], found['id'])
        compact, _ = self.call('GET', '/tasks?' + urlencode({'q': self.prefix, 'compact': 'true'}))
        item = next(task for task in compact['items'] if task['id'] == self.task['id'])
        self.assertEqual(self.task['summary'], item['summary'])
        self.assertNotIn('body', item)
        before, _ = self.call('GET', '/tasks?' + urlencode({'q': self.prefix + ' rejected create'}))
        self.call('POST', '/tasks', body={'projectId': None, 'parentTaskId': None,
                  'summary': self.prefix + ' rejected create', 'url': None,
                  'externalReferences': [reference]}, status=409, code='CONFLICT')
        after, _ = self.call('GET', '/tasks?' + urlencode({'q': self.prefix + ' rejected create'}))
        self.assertEqual(before, after)
        duplicate = self.create('tasks', {'projectId': None, 'parentTaskId': None,
                                         'summary': self.prefix + ' duplicate', 'url': None})
        _, duplicate_headers = self.call('GET', '/tasks/' + duplicate['id'])
        self.call('PUT', f'/tasks/{duplicate["id"]}/external-references', body=reference,
                  headers={'If-Match': duplicate_headers['ETag']}, status=409, code='CONFLICT')
        linked, headers = self.call('GET', '/tasks/' + self.task['id'])
        activity = self.create('activities', {'taskId': linked['id'], 'start': '2026-03-29T00:00:00Z',
            'end': '2026-03-29T01:00:00Z', 'summary': '', 'labelIds': []})
        unlinked, _ = self.call('DELETE', f'/tasks/{linked["id"]}/external-references?' + query,
                                headers={'If-Match': headers['ETag']})
        self.assertEqual([], unlinked['externalReferences'])
        retained, _ = self.call('GET', '/activities/' + activity['id'])
        self.assertEqual(activity, retained)

    def test_daylight_saving_report_preserves_actual_duration(self):
        activity = self.create('activities', {'taskId': self.task['id'], 'start': '2026-03-28T23:00:00Z',
            'end': '2026-03-29T22:00:00Z', 'summary': '', 'labelIds': []})
        query = urlencode({'from': '2026-03-28T23:00:00Z', 'to': '2026-03-29T22:00:00Z',
                           'zoneId': 'Europe/Oslo', 'taskId': self.task['id']})
        report, _ = self.call('GET', '/reports/activities?' + query)
        self.assertEqual('PT23H', report['total'])
        self.assertEqual([{'date': '2026-03-29', 'total': 'PT23H',
                           'tasks': [{'taskId': self.task['id'], 'total': 'PT23H'}]}], report['days'])
        bad = urlencode({'from': activity['start'], 'to': activity['end'], 'zoneId': 'Invalid/Zone'})
        self.call('GET', '/reports/activities?' + bad, status=422, code='VALIDATION')

    def test_cursor_rejects_foreign_owner_and_changed_revision(self):
        for suffix in [' two', ' three']:
            self.create('projects', {'name': self.prefix + suffix})
        query = {'limit': 2, 'q': self.prefix}
        first, _ = self.call('GET', '/projects?' + urlencode(query))
        self.assertEqual(2, len(first['items']))
        self.assertIsNotNone(first['nextCursor'])
        continuation = '/projects?' + urlencode({**query, 'cursor': first['nextCursor']})
        self.call('GET', continuation, owner='b', status=400, code='BAD_REQUEST')
        second, _ = self.call('GET', continuation)
        self.assertEqual(1, len(second['items']))
        self.assertIsNone(second['nextCursor'])
        self.assertEqual(first['revision'], second['revision'])
        self.assertEqual(3, len({row['id'] for row in first['items'] + second['items']}))
        self.create('projects', {'name': self.prefix + ' four'})
        self.call('GET', continuation, status=409, code='CURSOR_EXPIRED')

    def test_import_is_atomic_and_replayed_with_fresh_ids(self):
        source_project, source_task, missing_label = [str(uuid4()) for _ in range(3)]
        data = {'format': 'timekeeper-domain-v1', 'zoneId': 'UTC',
                'projects': [{'id': source_project, 'name': self.prefix}],
                'tasks': [{'id': source_task, 'projectId': source_project, 'parentTaskId': None,
                           'summary': self.prefix, 'url': None, 'externalReferences': []}],
                'labels': [], 'activities': [{'id': str(uuid4()), 'taskId': source_task,
                    'start': '2026-03-29T00:00:00Z', 'end': '2026-03-29T01:00:00Z',
                    'summary': '', 'labelIds': [missing_label], 'manual': True}]}
        before, _ = self.call('GET', '/data/export')
        self.call('POST', '/data/import', body=data, headers=self.key(), status=422, code='VALIDATION')
        after, _ = self.call('GET', '/data/export')
        self.assertEqual(before, after)
        data['activities'][0]['labelIds'] = []
        key = self.key()
        imported, _ = self.call('POST', '/data/import', body=data, headers=key, status=201)
        kinds = {'PROJECT': 'projects', 'TASK': 'tasks', 'LABEL': 'labels', 'ACTIVITY': 'activities'}
        for mapping in imported['ids']:
            self.assertNotEqual(mapping['sourceId'], mapping['id'])
            self.created.append(('a', kinds[mapping['entityType']], mapping['id']))
        self.assertEqual(3, len(imported['ids']))
        replay, _ = self.call('POST', '/data/import', body=data, headers=key, status=201)
        self.assertEqual(imported, replay)
        mapping = {row['sourceId']: row['id'] for row in imported['ids']}
        task, _ = self.call('GET', '/tasks/' + mapping[source_task])
        self.assertEqual(mapping[source_project], task['projectId'])

    def test_change_feed_is_owner_scoped_and_replay_emits_no_duplicate(self):
        head_a, _ = self.call('GET', '/projects')
        head_b, _ = self.call('GET', '/projects', owner='b')
        project = self.create('projects', {'name': self.prefix + ' change'})
        changes, _ = self.call('GET', '/changes?' + urlencode({'after': head_a['revision']}))
        self.assertTrue(any(row['entityId'] == project['id'] for row in changes['items']))
        self.assertTrue(all(row['sequence'] > head_a['revision'] for row in changes['items']))
        foreign, _ = self.call('GET', '/changes?' + urlencode({'after': head_b['revision']}), owner='b')
        self.assertEqual([], foreign['items'])
        self.assertEqual(head_b['revision'], foreign['nextSequence'])
        self.call('GET', '/changes?after=9007199254740991', status=409, code='RESYNC_REQUIRED')
        self.call('GET', '/activities/active', status=204)
        key = self.key()
        first, _, body = self.start(self.task, headers=key)
        head, _ = self.call('GET', '/projects')
        self.call('POST', '/activities/start', body=body, headers=key, status=201)
        replay_changes, _ = self.call('GET', '/changes?' + urlencode({'after': head['revision']}))
        self.assertEqual([], replay_changes['items'])


def main():
    global BASE_URL, TOKENS
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base-url', required=True, help='Isolated test server API base URL')
    args = parser.parse_args()
    BASE_URL = args.base_url.rstrip('/')
    url = urlsplit(BASE_URL)
    if url.scheme not in ('http', 'https') or not url.hostname or url.username or url.password:
        parser.error('Use an HTTP(S) base URL without embedded credentials')
    env = {'a': 'TIMEKEEPER_TEST_TOKEN_A', 'b': 'TIMEKEEPER_TEST_TOKEN_B',
           'read': 'TIMEKEEPER_TEST_TOKEN_READ_ONLY'}
    missing = [name for name in env.values() if not os.environ.get(name)]
    if missing:
        parser.error('Missing test fixture configuration: ' + ', '.join(missing))
    TOKENS = {owner: os.environ[name] for owner, name in env.items()}
    result = unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromTestCase(HttpAcceptance))
    return 0 if result.wasSuccessful() else 1


if __name__ == '__main__':
    sys.exit(main())
