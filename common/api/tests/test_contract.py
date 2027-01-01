"""Validate the published contract and representative client/error boundaries."""
import copy
import json
from pathlib import Path
import unittest

from jsonschema import Draft202012Validator, FormatChecker
from openapi_spec_validator import validate
from referencing import Registry, Resource
from referencing.jsonschema import DRAFT202012

CONTRACT = json.loads((Path(__file__).parents[1] / 'openapi.json').read_text())
URI = 'urn:timekeeper:openapi:v1'
REGISTRY = Registry().with_resource(URI, Resource.from_contents(
    CONTRACT, default_specification=DRAFT202012))
ID = '00000000-0000-4000-8000-000000000001'


def validator(name):
    return Draft202012Validator({'$ref': f'{URI}#/components/schemas/{name}'},
                                registry=REGISTRY, format_checker=FormatChecker())


class ContractTest(unittest.TestCase):
    def test_remarkable_credentials_are_one_use_and_never_returned(self):
        pairing = validator('RemarkablePairInput')
        pairing.validate({'code': 'abcdefgh'})
        for invalid in [{'password': 'password'}, {'code': 'short'}, {'code': 'abcdefgh', 'ownerId': 'other'},
                        {'code': 'abcdefgh', 'deviceDesc': 'anything'}, {'code': 'abcdefgh\n'}]:
            self.assertFalse(pairing.is_valid(invalid))
        schema = CONTRACT['components']['schemas']['RemarkablePairInput']
        self.assertTrue(schema['properties']['code']['writeOnly'])
        public = validator('RemarkableConnection')
        status = dict(available=True, paired=True, reconnect=False, busy=False, automaticWrites=False,
                      lastCheck=None, itemCount=None, schemaVersion=None, problem=None)
        public.validate(status)
        for field in ['code', 'token', 'device', 'account', 'credential', 'generation']:
            self.assertFalse(public.is_valid({**status, field: 'secret'}))
        public.validate({**status, 'automaticWrites': True})
        self.assertFalse(public.is_valid({**status, 'automaticWrites': 'on'}))
        for path, method in [('/remarkable', 'delete'), ('/remarkable/pair', 'post'), ('/remarkable/check', 'post')]:
            operation = CONTRACT['paths'][path][method]
            self.assertEqual('write', operation['x-required-permission'])
            self.assertIn({'$ref': '#/components/parameters/IfMatch'}, operation['parameters'])
            self.assertIn('412', operation['responses'])
            self.assertIn('428', operation['responses'])

    def test_remarkable_selection_uses_entry_ids_and_distinguishes_automatic_from_capability(self):
        request = validator('RemarkableSelectionInput')
        rules = {'included': [ID], 'excluded': [], 'paused': False}
        request.validate(rules)
        request.validate({**rules, 'automatic': True})
        self.assertFalse(request.is_valid({**rules, 'automatic': 'true'}))
        for invalid in [{'included': ['folder/Note.md']}, {'excluded': [ID, ID]}, {'paused': 1},
                        {'automaticWrites': True}, {'ownerId': 'other'}, {'remoteAccount': 'other'}]:
            self.assertFalse(request.is_valid({**rules, **invalid}))
        response = validator('RemarkableSelection')
        page = {**rules, 'automaticWrites': False, 'ancestors': [], 'items': [
            {'id': ID, 'kind': 'FOLDER', 'name': 'Notes', 'selected': True, 'inherited': False}]}
        response.validate(page)
        response.validate({**page, 'automaticWrites': True, 'automaticAvailable': True})
        self.assertFalse(response.is_valid({**page, 'items': [{**page['items'][0], 'kind': 'BINARY'}]}))
        operation = CONTRACT['paths']['/remarkable/selection']
        self.assertEqual('read', operation['get']['x-required-permission'])
        self.assertEqual('write', operation['put']['x-required-permission'])
        self.assertIn({'$ref': '#/components/parameters/IfMatch'}, operation['put']['parameters'])
        self.assertIn('412', operation['put']['responses'])

    def test_sync_one_remarkable_note_requires_write_and_a_selection_etag(self):
        operation = CONTRACT['paths']['/remarkable/selection/{entryId}']['post']
        self.assertEqual('write', operation['x-required-permission'])
        self.assertIn({'$ref': '#/components/parameters/IfMatch'}, operation['parameters'])
        self.assertNotIn('requestBody', operation)
        for status in ('403', '404', '409', '412', '428'):
            self.assertIn(status, operation['responses'])

    def test_remarkable_sync_exposes_local_review_only_and_requires_the_snapshot(self):
        validate = validator('RemarkableSyncStatus')
        item = dict(entryId=ID, name='Journal', reason='OVERLAP', folder=False, comparison=True)
        page = dict(phase='ATTENTION', canRequest=True, queued=1, review=2, blocked=0,
                    lastSuccess=None, problem=None, retryAt=None, issues=[item], nextOffset=1)
        validate.validate(page)
        attachment = dict(item, reason='ATTACHMENT', comparison=False)
        validate.validate({**page, 'issues': [attachment]})
        self.assertFalse(validate.is_valid({**page, 'issues': [dict(attachment, path='private.png')]}))
        held = dict(item, name='Studio', reason='EXCLUDED_CHILD', folder=True, comparison=False)
        validate.validate({**page, 'issues': [held]})
        self.assertFalse(validate.is_valid({**page, 'issues': [dict(held, excludedChild='Private.md')]}))
        for invalid in [dict(phase='DELIVERED'), dict(queued=-1), dict(token='secret'), dict(owner='other')]:
            self.assertFalse(validate.is_valid({**page, **invalid}))
        for field in ['remote', 'hash', 'notebook', 'account', 'description', 'source']:
            self.assertFalse(validate.is_valid({**page, 'issues': [{**item, field: 'private'}]}))
        operations = CONTRACT['paths']['/remarkable/sync']
        self.assertEqual('read', operations['get']['x-required-permission'])
        self.assertEqual('write', operations['post']['x-required-permission'])
        self.assertIn({'$ref': '#/components/parameters/IfMatch'}, operations['post']['parameters'])
        self.assertNotIn('requestBody', operations['post'])
        for operation in operations.values():
            self.assertIn('412', operation['responses'])
            self.assertIn('428', operation['responses'])

    def test_review_describes_graphic_changes_without_native_identifiers_or_file_paths(self):
        validate = validator('RemarkableComparison')
        page = dict(pages=3, panels=[], unavailable=False)
        review = dict(name='Plan.md', reason='LAYOUT', online=True, updated=True, common='A', local='B',
                      cloud='A', canUseLocal=False, canUseCloud=False, page=0, originalLayout=page, cloudLayout=page)
        validate.validate(review)
        moved = dict(page=1, kind='PLACEMENT')
        validate.validate({**review, 'graphicChanges': [moved, dict(page=2, kind='MISSING')]})
        for wrong in [dict(asset=ID), dict(member='photo.png'), dict(kind='DELETE'), dict(page=-1)]:
            self.assertFalse(validate.is_valid({**review, 'graphicChanges': [{**moved, **wrong}]}))
        self.assertFalse(validate.is_valid({**review, 'graphicChanges': [moved] * 9}))

    def test_diagram_layers_are_bounded_read_only_and_never_identify_the_provider(self):
        operation = CONTRACT['paths']['/remarkable/diagrams/{entryId}']
        self.assertEqual({'get'}, set(operation))
        self.assertEqual('read', operation['get']['x-required-permission'])
        self.assertIn({'$ref': '#/components/parameters/IfMatch'}, operation['get']['parameters'])
        validate = validator('RemarkableDiagrams')
        figure = dict(language='mermaid', line=2, source='flowchart LR', diagram='aQ==')
        old = dict(language='plantuml', page=3, previousSource='@startuml', previous='AA==', ink='AA==')
        body = dict(review=False, restored=True, limited=False, figures=[figure, old])
        validate.validate(body)
        for bad in [dict(figure, notebook=ID), dict(figure, ink='AA=='), dict(figure, previous='AA=='),
                    dict(old, page=1), dict(figure, diagram='a' * 1398105), dict(language='mermaid')]:
            self.assertFalse(validate.is_valid(dict(body, figures=[bad])))
        self.assertFalse(validate.is_valid(dict(body, figures=[old] * 17)))

    def test_review_commands_require_a_current_local_comparison_and_never_take_provider_identifiers(self):
        command = validator('RemarkableDecision')
        for action in ['LOCAL', 'CLOUD', 'BOTH']:
            command.validate({'choice': action})
            self.assertFalse(command.is_valid({'choice': action, 'text': 'ignored'}))
        command.validate({'choice': 'MERGE', 'text': 'updated 🔧'})
        command.validate({'choice': 'MERGE', 'text': 'updated 🔧', 'localOnly': True})
        command.validate({'choice': 'CLOUD', 'localOnly': True})
        for invalid in [{}, {'choice': 'MERGE'}, {'choice': 'DELETE'}, {'choice': 'CLOUD', 'revision': 'stale'},
                        {'choice': 'BOTH', 'localOnly': True}, {'choice': 'LOCAL', 'localOnly': False},
                        {'choice': 'MERGE', 'text': 'draft', 'account': 'other'}]:
            self.assertFalse(command.is_valid(invalid))
        path = '/remarkable/reviews/{entryId}'
        for op, access in [(CONTRACT['paths'][path]['get'], 'read'), (CONTRACT['paths'][path]['put'], 'write'),
                           (CONTRACT['paths'][path + '/archive']['get'], 'read')]:
            self.assertEqual(access, op['x-required-permission'])
            self.assertIn('412', op['responses'])
            self.assertIn('428', op['responses'])
            if op['operationId'] != 'remarkableReview':
                self.assertIn({'$ref': '#/components/parameters/IfMatch'}, op['parameters'])

    def test_native_recovery_file_paths_cannot_supply_credentials_or_commands(self):
        entry = validator('AccountArchiveRemarkableFile')
        record = dict(path='vault/remarkable/' + ID + '/notebook.rmdoc', bytes=43, sha256='c' * 64)
        entry.validate(record)
        for name in ['credentials.json', 'queue.json', '../source.md', 'notebook.pdf', 'source.md/other']:
            self.assertFalse(entry.is_valid({**record, 'path': 'vault/remarkable/' + ID + '/' + name}))
        for invalid in [dict(bytes=-1), dict(bytes=67108865), dict(sha256='bad'), dict(ownerId='other')]:
            self.assertFalse(entry.is_valid({**record, **invalid}))

    def test_client_retirement_is_optional_boolean_and_portable(self):
        client={'name':'Historical client','color':'#176653'}
        for schema in ['ClientInput','TransferClient']:
            value=client if schema=='ClientInput' else {**client,'id':'12345678-1234-4234-8234-123456789abc'}
            validator(schema).validate(value)
            validator(schema).validate({**value,'retired':True})
            for invalid in ['true',None,1]:
                self.assertFalse(validator(schema).is_valid({**value,'retired':invalid}))

    def test_place_search_returns_only_bounded_public_coordinates_and_cannot_accept_an_owner(self):
        value={'items':[{'name':'Trondheim, Trøndelag, Norge','latitude':63.4304,'longitude':10.3952}]}
        validator('WeatherLocationResults').validate(value)
        self.assertFalse(validator('WeatherLocationResults').is_valid({'items':value['items']*9}))
        self.assertFalse(validator('WeatherLocationResults').is_valid({'items':[{**value['items'][0],'ownerId':'foreign'}]}))
        self.assertFalse(validator('WeatherLocationResults').is_valid({'items':[{'name':'Invalid','latitude':91,'longitude':0}]}))
        operation=CONTRACT['paths']['/daily-banners/locations']['get']
        self.assertEqual('read',operation['x-required-permission'])
        self.assertEqual({'q','language'},{p['name'] for p in operation['parameters']})

    def test_note_task_resolution_requires_a_saved_source_location_and_write_authority(self):
        value={'sourceType':'VAULT_CONTENT','sourceKey':ID,'offset':42}
        validator('NoteTaskResolveInput').validate(value)
        for invalid in [{**value,'offset':-1},{**value,'offset':1.5},{**value,'sourceType':'TASK'},{**value,'ownerId':'foreign'},{k:v for k,v in value.items() if k!='offset'}]:
            self.assertFalse(validator('NoteTaskResolveInput').is_valid(invalid))
        operation=CONTRACT['paths']['/notes/tasks/resolve']['post']
        self.assertEqual('write',operation['x-required-permission'])
        self.assertIn({'$ref':'#/components/parameters/IfMatch'},operation['parameters'])
        self.assertEqual('#/components/schemas/Task',operation['responses']['200']['content']['application/json']['schema']['$ref'])

    def test_temporary_oauth_verification_has_bounded_redacted_results(self):
        validator('TaskProviderAuthorizeInput').validate({'verification': True, 'services': {'tasks': True, 'calendars': False}})
        self.assertFalse(validator('TaskProviderAuthorizeInput').is_valid({'verification': 'true'}))
        checks = {name: {'status': 'PASSED', 'code': None} for name in
                  ['configuration', 'authorization', 'offlineAccess', 'calendars', 'tasks', 'taskWrites']}
        result = {'verification': True, 'provider': 'google', 'checkedAt': '2026-11-14T12:00:00Z',
                  'status': 'PASSED', 'checks': checks}
        validator('InternetAccountVerification').validate(result)
        for secret in ['accessToken', 'refreshToken', 'grantCredential', 'clientSecret', 'remoteAccountId']:
            self.assertFalse(validator('InternetAccountVerification').is_valid({**result, secret: 'private'}))
        for invalid in [{'status': 'FAILED', 'code': 'private provider response'},
                        {'status': 'FAILED', 'code': None, 'message': 'private provider response'}]:
            self.assertFalse(validator('InternetAccountVerification').is_valid(
                {**result, 'checks': {**checks, 'authorization': invalid}}))
        validator('InternetAccountVerificationCancellation').validate({'verification': True, 'cancelled': True})
        cancellation = CONTRACT['paths']['/task-providers/cancel']['post']['responses']
        self.assertIn('200', cancellation)
        self.assertIn('204', cancellation)

    def test_password_change_accepts_exactly_one_scoped_proof_without_owner_injection(self):
        password='a sufficiently long new password'
        proof='p'*43
        for evidence in [{'currentPassword':'old password'},{'proof':proof}]:
            validator('PasswordInput').validate({'newPassword':password,**evidence})
        for invalid in [{'newPassword':password},{'newPassword':password,'proof':proof,'currentPassword':'old'},
                        {'newPassword':password,'proof':proof,'ownerId':'another-owner'},
                        {'newPassword':password,'proof':'not-a-proof'}, {'newPassword':'short','proof':proof}]:
            self.assertFalse(validator('PasswordInput').is_valid(invalid))
        validator('PasskeyActionInput').validate({'action':'PASSWORD'})
        for invalid in [{'action':'PASSWORD','id':ID}, {'action':'PASSWORD','newPassword':password}]:
            self.assertFalse(validator('PasskeyActionInput').is_valid(invalid))

    def test_internet_account_setup_redacts_credentials_and_guards_secret_updates(self):
        value={'mode':'SHARED','status':'NOT_CHECKED','publicOrigin':'https://dagsverk.example.test',
               'callbackUrl':'https://dagsverk.example.test/web/task-provider-callback.html',
               'serviceUrl':None,'discoveryUrl':'https://turesheim.github.io/eclipse-timekeeper/connect/service.json',
               'googleRedirectUrl':None,'googleConfigured':None,'microsoftConfigured':None,
               'version':0,'effectiveVersion':0,'restartRequired':False,'canEdit':True,
               'saved':{'mode':'SHARED','serviceUrl':None,'googleClientId':'','googleClientSecretConfigured':False},
               'effective':{'mode':'SHARED','serviceUrl':None,'googleClientId':'','googleClientSecretConfigured':False}}
        validator('AdministrationInternetAccounts').validate(value)
        for secret in ['clientId','clientSecret','accessToken','refreshToken','grantCredential']:
            self.assertFalse(validator('AdministrationInternetAccounts').is_valid({**value,secret:'private'}))
        operation=CONTRACT['paths']['/admin/internet-accounts']['get']
        self.assertEqual('write',operation['x-required-permission'])
        self.assertEqual('no-store',operation['responses']['200']['headers']['Cache-Control']['schema']['const'])
        self.assertEqual({'get','put'},set(CONTRACT['paths']['/admin/internet-accounts']))
        command={'mode':'DIRECT','serviceUrl':None,'googleClientId':'public-id','googleSecretAction':'REPLACE','googleClientSecret':'private','currentPassword':'proof'}
        validator('AdministrationInternetAccountsInput').validate(command)
        self.assertFalse(validator('AdministrationInternetAccountsInput').is_valid({k:v for k,v in command.items() if k!='googleClientSecret'}))
        self.assertFalse(validator('AdministrationInternetAccountsInput').is_valid({**command,'googleSecretAction':'PRESERVE'}))

    def test_internet_account_services_and_calendar_choices_have_separate_owned_commands(self):
        for tasks,calendars in [(True,False),(False,True),(True,True)]:
            validator('TaskProviderAuthorizeInput').validate({'services':{'tasks':tasks,'calendars':calendars},'direction':'IMPORT'})
        for value in [{'services':{'tasks':False,'calendars':False}}, {'services':{'tasks':True,'calendars':True,'clientSecret':'private'}}, {'clientId':'operator-registration'}, {'services':{'tasks':True,'calendars':True,'writableTasks':True}}]:
            self.assertFalse(validator('TaskProviderAuthorizeInput').is_valid(value))
        command={'selectedCalendars':['work'],'calendarMappings':{'work':ID}}
        validator('InternetCalendarSelectionInput').validate(command)
        for extra in ({'selectedLists':['tasks']},{'ownerId':'another-owner'},{'accessToken':'private'}):
            self.assertFalse(validator('InternetCalendarSelectionInput').is_valid({**command,**extra}))
        operation=CONTRACT['paths']['/task-providers/{id}/calendars']['put']
        self.assertEqual('write',operation['x-required-permission'])
        self.assertIn({'$ref':'#/components/parameters/IfMatch'},operation['parameters'])

    def test_identity_decisions_cannot_inject_remote_fields_or_replace_without_a_native_revision(self):
        create={'externalId':'observed-id','decision':'IMPORT'}
        validator('TaskProviderIdentityDecisionInput').validate(create)
        replacement={**create,'decision':'REPLACE','taskId':ID,'taskEtag':'"task-current"','previous':{'providerId':'google','repositoryId':'account/list','externalId':'old-id'}}
        validator('TaskProviderIdentityDecisionInput').validate(replacement)
        for invalid in [{**create,'fields':{'summary':'injected'}},{**create,'taskId':ID},{**replacement,'taskEtag':'*'},{**replacement,'ownerId':'foreign'}, {k:v for k,v in replacement.items() if k!='previous'}]:
            self.assertFalse(validator('TaskProviderIdentityDecisionInput').is_valid(invalid))
        validator('TaskProviderSelectionInput').validate({'selectedLists':['list'],'reviewAdditions':False})

    def test_unidentified_creation_requires_an_explicit_separate_import_acknowledgement(self):
        command={'acknowledgePossibleSeparateImport':True}
        validator('TaskProviderLeaveUnresolvedInput').validate(command)
        for invalid in [{},{'acknowledgePossibleSeparateImport':False},{**command,'externalId':'guessed'},{**command,'ownerId':'foreign'}]:
            self.assertFalse(validator('TaskProviderLeaveUnresolvedInput').is_valid(invalid))
        path='/task-providers/{connection}/writes/{id}/leave-unresolved'
        self.assertEqual('write',CONTRACT['paths'][path]['post']['x-required-permission'])
        self.assertIn({'$ref':'#/components/parameters/IfMatch'},CONTRACT['paths'][path]['post']['parameters'])

    def test_incoming_reviews_require_fresh_comparison_and_cannot_inject_observations(self):
        base='/task-providers/{connection}/reviews/{list}'
        self.assertEqual('read',CONTRACT['paths'][base]['get']['x-required-permission'])
        operation=CONTRACT['paths'][base+'/{task}']['post']
        self.assertEqual('write',operation['x-required-permission'])
        self.assertIn({'$ref':'#/components/parameters/IfMatch'},operation['parameters'])
        for decision in ['LOCAL','REMOTE','DELETE']:
            validator('TaskProviderReviewInput').validate({'decision':decision,'taskEtag':'"current"'})
        for invalid in [{'decision':'LOCAL'}, {'decision':'LOCAL','taskEtag':'*'}, {'decision':'REMOTE','taskEtag':'"v1"','fields':{'summary':'unobserved'}}, {'decision':'DELETE','taskEtag':'"v1"','ownerId':'foreign'}]:
            self.assertFalse(validator('TaskProviderReviewInput').is_valid(invalid))

    def test_reviewed_google_writes_bind_an_owned_task_and_exact_proposal(self):
        command={'taskId':ID,'listId':ID,'action':'UPDATE'}
        validator('TaskProviderWriteInput').validate(command)
        validator('TaskProviderWriteInput').validate({**command,'action':'CREATE'})
        for value in [{**command,'action':'UPSERT'},{**command,'accessToken':'private'},{**command,'ownerId':'foreign'},{'taskId':ID,'action':'DELETE'}]:
            self.assertFalse(validator('TaskProviderWriteInput').is_valid(value))
        base='/task-providers/{connection}/writes'
        self.assertEqual('write',CONTRACT['paths'][base]['post']['x-required-permission'])
        self.assertEqual('read',CONTRACT['paths'][base]['get']['x-required-permission'])
        for path,method in [(base+'/{id}/confirm','post'),(base+'/{id}','delete')]:
            self.assertIn({'$ref':'#/components/parameters/IfMatch'},CONTRACT['paths'][path][method]['parameters'])
        self.assertIn('202',CONTRACT['paths'][base+'/{id}/confirm']['post']['responses'])
        self.assertFalse(validator('TaskProviderWriteInput').is_valid({**command,'writeFields':{'summary':'unreviewed'}}))

    def test_creation_identity_recovery_is_conditional_owned_and_cannot_accept_raw_provider_fields(self):
        base='/task-providers/{connection}/writes/{id}'
        self.assertEqual('read',CONTRACT['paths'][base+'/candidates']['get']['x-required-permission'])
        identity=CONTRACT['paths'][base+'/identity']['post']
        self.assertEqual('write',identity['x-required-permission'])
        self.assertIn({'$ref':'#/components/parameters/IfMatch'},identity['parameters'])
        value={'externalId':'provider-id','scanEtag':'"scan-current"','taskEtag':'"task-current"'}
        validator('TaskProviderCreationIdentityInput').validate(value)
        validator('TaskProviderCreationIdentityInput').validate({**value,'taskEtag':None})
        for invalid in [{k:v for k,v in value.items() if k!='scanEtag'},{**value,'externalId':''},{**value,'ownerId':'foreign'},{**value,'fields':{'summary':'unreviewed'}},{**value,'accessToken':'private'}]:
            self.assertFalse(validator('TaskProviderCreationIdentityInput').is_valid(invalid))

    def test_search_calendar_details_are_typed_and_do_not_require_a_saved_note(self):
        operation=CONTRACT['paths']['/notes/search/calendar/{id}']['get']
        self.assertEqual('read',operation['x-required-permission'])
        event={'id':ID,'definitionId':'a'*64,'subscriptionId':ID,'uid':'event-uid','recurrenceId':'',
               'title':'Sky planning','description':'Calibration','location':'Observatory','recurring':True,
               'seriesDefinition':True,'eventKey':None,'calendarName':'Calendar','clientId':ID,'clientName':'Client','color':'#305070'}
        hit={'calendarEvent':event,'excerpt':{'text':'Calibration','highlights':[{'start':0,'end':11}]}}
        self.assertTrue(validator('NotesSearchHit').is_valid(hit))
        self.assertFalse(validator('NotesSearchHit').is_valid({'excerpt':hit['excerpt']}))
        for extra in ({'url':'https://private.example/feed'},{'ownerId':'foreign'},{'noteEntryId':'invalid'}):
            self.assertFalse(validator('NotesSearchHit').is_valid({**hit,'calendarEvent':{**event,**extra}}))
        self.assertTrue(validator('NotesSearchCalendarEvent').is_valid({**event,'noteEntryId':ID}))
    def test_document_title_rename_is_private_conditional_and_strict(self):
        operation=CONTRACT['paths']['/notes/entries/{id}/title']['put']
        self.assertEqual('write',operation['x-required-permission'])
        self.assertIn({'$ref':'#/components/parameters/IfMatch'},operation['parameters'])
        self.assertIn('409',operation['responses']);self.assertIn('412',operation['responses'])
        self.assertTrue(validator('VaultTitleInput').is_valid({'title':'CVE-2026-111943'}))
        for value in [{},{'title':''},{'title':'x','ownerId':'foreign'},{'title':3}]:
            self.assertFalse(validator('VaultTitleInput').is_valid(value))

    def test_task_provider_connections_keep_credentials_out_of_public_state(self):
        connection={'id':ID,'ownerId':'owner-a','providerId':'google','remoteAccountId':'stable-account','name':'Tasks','enabled':True,
                    'version':0,'direction':'IMPORT','syncing':False,'pendingCount':0,'listErrors':{},'lastAttempt':None,'lastSuccess':None,
                    'nextRefresh':'2026-11-09T12:00:00Z','lastError':None,'selectedLists':[],
                    'availableLists':[{'id':'remote-list','name':'Work','kind':'STANDARD','shared':False,'owner':True}]}
        validator('TaskProviderConnection').validate(connection)
        for field in ['accessToken','refreshToken','clientSecret','settingsHash','observation','scopes']:
            self.assertFalse(validator('TaskProviderConnection').is_valid({**connection,field:'private'}))
        self.assertTrue(validator('TaskProviderSelectionInput').is_valid({'selectedLists':['remote-list']}))
        self.assertFalse(validator('TaskProviderSelectionInput').is_valid({'selectedLists':['remote-list','remote-list']}))
        self.assertFalse(validator('TaskProviderSelectionInput').is_valid({'selectedLists':[],'ownerId':'foreign'}))
        for value in [{},{'direction':'IMPORT'},{'direction':'TWO_WAY'}]:
            self.assertTrue(validator('TaskProviderAuthorizeInput').is_valid(value))
        for value in [{'direction':'EXPORT'},{'direction':'TWO_WAY','ownerId':'foreign'},{'writable':True}]:
            self.assertFalse(validator('TaskProviderAuthorizeInput').is_valid(value))
        validator('TaskProviderConnection').validate({**connection,'direction':'TWO_WAY'})
        for name in ['TaskProviderCompleteInput','TaskProviderCancelInput']:
            self.assertTrue(CONTRACT['components']['schemas'][name]['properties']['state']['writeOnly'])
        self.assertTrue(CONTRACT['components']['schemas']['TaskProviderCompleteInput']['properties']['code']['writeOnly'])
        validator('TaskProviderCompleteInput').validate({'state':'a'*43,'code':'private opaque code'})
        for value in [{'state':'a'*43,'code':'private\ncode'},{'state':'a'*42,'code':'code'},{'state':'a'*43,'code':'code','ownerId':'foreign'}]:
            self.assertFalse(validator('TaskProviderCompleteInput').is_valid(value))
        for path,method in [('/task-providers/{id}','delete'),('/task-providers/{id}/lists','put')]:
            self.assertIn({'$ref':'#/components/parameters/IfMatch'},CONTRACT['paths'][path][method]['parameters'])
        self.assertIn('202',CONTRACT['paths']['/task-providers/{id}/refresh']['post']['responses'])
    def test_note_bookmarks_have_separate_conditional_private_metadata(self):
        operations=CONTRACT['paths']['/notes/bookmark']
        self.assertEqual({'get','put'},set(operations))
        self.assertEqual('read',operations['get']['x-required-permission'])
        self.assertEqual('write',operations['put']['x-required-permission'])
        self.assertIn({'$ref':'#/components/parameters/IfMatch'},operations['put']['parameters'])
        self.assertIn('412',operations['put']['responses']);self.assertIn('428',operations['put']['responses'])
        self.assertTrue(validator('NoteBookmarkInput').is_valid({'bookmarked':True}))
        for value in ({'bookmarked':'true'},{'bookmarked':True,'body':'changed'},{'bookmarked':True,'ownerId':'foreign'},{}):
            self.assertFalse(validator('NoteBookmarkInput').is_valid(value))
        state={'sourceType':'DAY_NOTE','sourceKey':'2026-11-08','bookmarked':False,'version':0}
        self.assertTrue(validator('NoteBookmarkState').is_valid(state))
        self.assertFalse(validator('NoteBookmarkState').is_valid({**state,'sourceType':'TASK'}))
        self.assertTrue(validator('ArchivedNoteBookmark').is_valid({'sourceType':'VAULT_CONTENT','sourceKey':ID}))
        self.assertFalse(validator('ArchivedNoteBookmark').is_valid({'sourceType':'VAULT_CONTENT','sourceKey':ID,'ownerId':'foreign'}))

    def test_note_client_choices_cannot_write_content_or_choose_another_owner(self):
        operation = CONTRACT['paths']['/notes/client']['put']
        self.assertEqual('write', operation['x-required-permission'])
        self.assertIn({'$ref':'#/components/parameters/IfMatch'}, operation['parameters'])
        for status in ('403', '404', '412', '428'):
            self.assertIn(status, operation['responses'])
        for value in ({'clientId': ID}, {'clientId': None}):
            self.assertTrue(validator('NoteClientInput').is_valid(value))
        for value in ({}, {'clientId': True}, {'clientId': 'invalid'},
                      {'clientId': ID, 'body': 'changed'}, {'clientId': ID, 'ownerId': 'foreign'}):
            self.assertFalse(validator('NoteClientInput').is_valid(value))

    def test_calendar_task_catalog_is_read_only_paged_and_includes_real_optional_deadlines(self):
        operation=CONTRACT['paths']['/calendar-tasks']
        self.assertEqual({'get'},set(operation));self.assertEqual('read',operation['get']['x-required-permission'])
        task={'id':'a'*64,'uid':'provider-id','recurrenceId':'','summary':'Undated task','description':'Body','location':'','url':'','status':'NEEDS-ACTION','recurring':False,'start':None,'due':None,'categories':['Review'],'subscriptionId':ID,'calendarName':'Private tasks','clientId':ID,'clientName':'Client','color':'#176653'}
        page={'items':[task],'revision':1,'nextCursor':None,'snapshot':'"source-snapshot"','zoneId':'Europe/Oslo','errors':{}}
        self.assertTrue(validator('CalendarTasks').is_valid(page))
        for invalid in ({**task,'due':{'kind':'DATE','date':'not a date'}},{**task,'status':'UNKNOWN'},{**task,'feedUrl':'https://secret.invalid/private'},{**task,'ownerId':'another-account'}):
            self.assertFalse(validator('CalendarTask').is_valid(invalid))

    def test_storage_usage_is_read_only_and_quota_edits_are_conditional_administrator_writes(self):
        usage=CONTRACT['paths']['/notes/storage']['get']
        self.assertEqual('read',usage['x-required-permission'])
        self.assertEqual('#/components/schemas/NotesStorage',usage['responses']['200']['content']['application/json']['schema']['$ref'])
        update=CONTRACT['paths']['/admin/notes/limits']['put']
        self.assertEqual('write',update['x-required-permission'])
        self.assertIn('412',update['responses']);self.assertIn('428',update['responses'])
        limits={'fileBytes':160000000,'markdownBytes':10000000,'totalBytes':5000000000,'entries':100000}
        self.assertTrue(validator('AdministrationNotesLimitsInput').is_valid({'limits':limits,'currentPassword':'administrator proof'}))
        for invalid in ({'limits':limits},{'limits':{**limits,'entries':3},'currentPassword':'proof'},{'limits':{**limits,'fileBytes':1000000001},'currentPassword':'proof'},{'limits':{**limits,'ownerId':'other'},'currentPassword':'proof'}):
            self.assertFalse(validator('AdministrationNotesLimitsInput').is_valid(invalid))

    def test_note_import_dates_are_optional_create_inputs_and_notes_export_is_an_owner_private_zip(self):
        value={'path':'Empty','createdAt':'2020-01-02T03:04:05.123456789Z','modifiedAt':'2021-02-03T04:05:06.987654321Z'}
        self.assertTrue(validator('VaultFolderInput').is_valid(value))
        self.assertTrue(validator('VaultFolderInput').is_valid({'path':'Empty'}))
        for invalid in ({**value,'createdAt':None},{**value,'modifiedAt':'yesterday'},{**value,'ownerId':'other'}):
            self.assertFalse(validator('VaultFolderInput').is_valid(invalid))
        query={item['name']:item for item in CONTRACT['paths']['/notes/files']['put']['parameters'] if 'name' in item}
        for date in ('createdAt','modifiedAt'):
            self.assertFalse(query[date]['required']);self.assertEqual('date-time',query[date]['schema']['format'])
        export=CONTRACT['paths']['/notes/export']['get']
        self.assertEqual('read',export['x-required-permission']);self.assertIn('application/zip',export['responses']['200']['content'])
    def test_note_creation_dates_are_optional_valid_timestamps_in_metadata_and_archives(self):
        for schema in ('VaultEntry', 'AccountArchiveVaultEntry'):
            field = CONTRACT['components']['schemas'][schema]['properties']['createdAt']
            self.assertTrue(Draft202012Validator(field, format_checker=FormatChecker()).is_valid('2026-11-04T10:30:00Z'))
            for invalid in ('yesterday', 123, None):
                self.assertFalse(Draft202012Validator(field, format_checker=FormatChecker()).is_valid(invalid))
            self.assertNotIn('createdAt', CONTRACT['components']['schemas'][schema]['required'])

    def test_journal_visibility_is_optional_and_boolean_in_settings_and_archives(self):
        for value in (True, False):
            self.assertTrue(validator('VaultSettingsInput').is_valid({'hideJournalFolder': value}))
        for value in ('true', 1, None):
            self.assertFalse(validator('VaultSettingsInput').is_valid({'hideJournalFolder': value}))
        self.assertTrue(validator('VaultSettingsInput').is_valid({}))
        archive_settings = CONTRACT['components']['schemas']['AccountArchiveVault']['properties']['settings']
        legacy = {'journalFolder': 'journal', 'eventsFolder': 'events', 'assetsFolder': 'assets', 'syncObsidianConfig': False}
        self.assertTrue(Draft202012Validator(archive_settings).is_valid(legacy))
        self.assertTrue(Draft202012Validator(archive_settings).is_valid({**legacy, 'hideJournalFolder': True}))
        self.assertFalse(Draft202012Validator(archive_settings).is_valid({**legacy, 'hideJournalFolder': 'true'}))

    def test_task_titles_accept_google_limit_without_widening_other_names(self):
        title='T'*1024
        value={'projectId':None,'parentTaskId':None,'summary':title,'url':None}
        for name in ('TaskInput','TaskCreateInput'):
            self.assertTrue(validator(name).is_valid(value),name)
            self.assertFalse(validator(name).is_valid({**value,'summary':title+'T'}),name)
        self.assertTrue(validator('TaskSyncFields').is_valid({'summary':title}))
        self.assertFalse(validator('TaskSyncFields').is_valid({'summary':title+'T'}))
        for name in ('Task','TransferTask'):
            self.assertEqual('#/components/schemas/TaskSummary',CONTRACT['components']['schemas'][name]['properties']['summary']['$ref'])
        self.assertTrue(validator('Name').is_valid('N'*1000))
        self.assertFalse(validator('Name').is_valid('N'*1001))

    def test_portable_zip_capacity_does_not_raise_json_or_per_request_limits(self):
        value={'fileName':'account.zip','mediaType':'application/zip','bytes':500000000,'sha256':'a'*64}
        validator('AccountArchiveUploadInput').validate(value)
        self.assertFalse(validator('AccountArchiveUploadInput').is_valid({**value,'mediaType':'application/json'}))
        self.assertFalse(validator('AccountArchiveUploadInput').is_valid({**value,'bytes':1073741825}))
        schema=CONTRACT['components']['schemas']['AccountArchiveUpload']['properties']
        self.assertEqual(1024,schema['chunkCount']['maximum']);self.assertEqual(1048576,schema['chunkBytes']['const'])
        index=next(p['schema'] for p in CONTRACT['paths']['/data/account/uploads/{id}/chunks/{index}']['parameters'] if p.get('name')=='index')
        self.assertEqual(schema['chunkCount']['maximum']-1,index['maximum'])

    def test_reminder_observation_masks_are_typed_and_ordinary_writes_stay_arrays(self):
        absolute={'id':ID,'kind':'ABSOLUTE','at':{'kind':'DATE_TIME','date':'2026-10-29','time':'09:00','timeZone':'Europe/Oslo'}}
        for reminders in ({}, {'ABSOLUTE':[]}, {'ABSOLUTE':[absolute]}, [], [absolute]):
            self.assertTrue(validator('TaskSyncFields').is_valid({'reminders':reminders}))
        for reminders in (None, {'absolute':[]}, {'ABSOLUTE':None}, {'CAR':[absolute]}, {'UNKNOWN':[]}, {'ABSOLUTE':[absolute]*101}):
            self.assertFalse(validator('TaskSyncFields').is_valid({'reminders':reminders}))
        self.assertFalse(validator('TaskRemindersInput').is_valid({'reminders':{'ABSOLUTE':[]}}))
        for kind in ('ABSOLUTE','RELATIVE','LOCATION','CAR','MESSAGE'):
            self.assertTrue(validator('TaskSyncFieldDecision').is_valid({'field':'reminders.'+kind,'outcome':'REMOTE_ONLY'}))
            self.assertTrue(validator('TaskSyncExportWarning').is_valid({'field':'reminders.'+kind,'reason':'NOT_WRITABLE'}))

    def test_provider_list_envelopes_are_optional_and_explicitly_cleared(self):
        envelope={'namespace':'icloud.reminders','version':1,'payload':{'future':{'unknown':[1,None,'retain']}}}
        for value in (envelope,None):
            self.assertTrue(validator('TaskListProviderDataInput').is_valid({'providerData':value}))
        for value in ({}, {'providerData':{'namespace':'icloud','version':0,'payload':{}}}, {'providerData':{**envelope,'payload':[]}}, {'providerData':envelope,'ownerId':ID}):
            self.assertFalse(validator('TaskListProviderDataInput').is_valid(value))
        for name in ('TaskList','TaskListSection','TransferTaskList','TransferTaskListSection'):
            self.assertIn('providerData',CONTRACT['components']['schemas'][name]['properties'])
            self.assertNotIn('providerData',CONTRACT['components']['schemas'][name]['required'])

    def test_sync_recurrence_uses_a_partial_mask_but_ordinary_edits_remain_complete(self):
        rule={'rule':'FREQ=WEEKLY;BYDAY=MO','end':'COUNT','until':None,'count':8}
        for value in ({}, {'series':rule}, {'series':None}, {'occurrences':[]}, {'series':None,'occurrences':[]}):
            self.assertTrue(validator('TaskSyncFields').is_valid({'recurrence':value}))
        for value in (None, {'unknown':[]}, {'occurrences':None}, {'series':{}}, {'series':rule,'extra':True}):
            self.assertFalse(validator('TaskSyncFields').is_valid({'recurrence':value}))
        self.assertFalse(validator('TaskRecurrence').is_valid({'series':rule}))
        self.assertTrue(validator('TaskRecurrence').is_valid({'series':rule,'occurrences':[]}))
        for field in ('recurrence.series','recurrence.occurrences'):
            self.assertTrue(validator('TaskSyncFieldDecision').is_valid({'field':field,'outcome':'INCOMPLETE_GROUP'}))
            self.assertTrue(validator('TaskSyncExportWarning').is_valid({'field':field,'reason':'INCOMPLETE_GROUP'}))

    def test_event_notes_preserve_identity_and_reject_unsafe_archive_names(self):
        key='ab'*32
        note={'body':'# Meeting\n','fromDate':'2026-10-29','toDate':'2026-10-30'}
        self.assertTrue(validator('EventNoteInput').is_valid(note))
        self.assertTrue(validator('EventNoteInput').is_valid({'body':''}))
        self.assertFalse(validator('EventNoteInput').is_valid({**note,'ownerId':ID}))
        self.assertFalse(validator('EventNoteInput').is_valid({'body':'x'*200001}))
        filename='event-'+ID+'-'+key+'.md'
        file={'path':filename,'bytes':232768,'sha256':'a'*64}
        self.assertTrue(validator('ArchiveJournalFile').is_valid(file))
        for name in ('../'+filename,'CON.md','event-'+ID+'-'+key+'?.md'):
            self.assertFalse(validator('ArchiveJournalFile').is_valid({**file,'path':name}))

    def test_complete_openapi_document(self):
        validate(CONTRACT)
        for schema in CONTRACT['components']['schemas'].values():
            Draft202012Validator.check_schema(schema)

    def test_instance_operations_require_browser_proof_and_expose_only_status(self):
        value = {'currentPassword':'current private credential','passphrase':'private encrypted backup phrase'}
        self.assertTrue(validator('InstanceBackupCreateInput').is_valid(value))
        self.assertFalse(validator('InstanceBackupCreateInput').is_valid({**value,'path':'/private/source'}))
        self.assertFalse(validator('InstanceBackupCreateInput').is_valid({'passphrase':value['passphrase']}))
        self.assertTrue(CONTRACT['components']['schemas']['InstanceBackupCreateInput']['properties']['passphrase']['writeOnly'])
        self.assertEqual({'id','type','state','version','updatedAt'},set(CONTRACT['components']['schemas']['InstanceOperation']['properties']))
        operation = CONTRACT['paths']['/admin/instance/backups']['post']
        self.assertIn('202',operation['responses'])
        self.assertIn({'$ref':'#/components/parameters/Csrf'},operation['parameters'])

    def test_instance_download_grant_is_a_cookie_not_a_url_credential(self):
        operation = CONTRACT['paths']['/admin/instance/operations/{id}/content']['get']
        self.assertEqual([{'browserSession': [],'instanceDownloadGrant': []}],operation['security'])
        self.assertIn('application/octet-stream',operation['responses']['200']['content'])
        self.assertEqual('cookie',CONTRACT['components']['securitySchemes']['instanceDownloadGrant']['in'])
        self.assertEqual({'id','downloadUrl','expiresAt'},set(CONTRACT['components']['schemas']['InstanceDownload']['properties']))

    def test_instance_upload_has_bounded_immutable_chunks_and_cannot_claim_restore_readiness(self):
        op=CONTRACT['paths']['/admin/instance/uploads/{id}/content']['put']
        self.assertTrue(any(p.get('name')=='offset' and p.get('required') for p in op['parameters']))
        self.assertEqual(1048576,op['requestBody']['content']['application/octet-stream']['schema']['maxLength'])
        self.assertIn('409',op['responses'])
        self.assertFalse(CONTRACT['components']['schemas']['InstanceArchiveReview']['properties']['restoreReady']['const'])
        self.assertEqual({'INVALID_INSTANCE_BACKUP','INVALID_INSTANCE_AUTHENTICATION'},set(CONTRACT['components']['schemas']['InstanceRestoreUpload']['properties']['validationCode']['enum']))
        self.assertTrue(validator('InstanceRestoreUploadInput').is_valid({'currentPassword':'private proof','bytes':1024,'sha256':'a'*64}))
        self.assertFalse(validator('InstanceRestoreUploadInput').is_valid({'currentPassword':'private proof','bytes':1024,'sha256':'a'*64,'path':'/outside'}))

    def test_target_review_is_advisory_and_requires_password_proof(self):
        operation=CONTRACT['paths']['/admin/instance/uploads/{id}/target']['post']
        self.assertEqual([{'browserSession':[]}],operation['security'])
        self.assertEqual({'$ref':'#/components/schemas/InstanceOperationProofInput'},operation['requestBody']['content']['application/json']['schema'])
        self.assertFalse(CONTRACT['components']['schemas']['InstanceRestoreTarget']['properties']['restoreReady']['const'])
        self.assertTrue(CONTRACT['components']['schemas']['InstanceRestoreTarget']['properties']['blockers']['uniqueItems'])

    def test_all_private_operations_require_authentication_and_permission(self):
        self.assertEqual([{'bearerAuth': []}, {'browserSession': []}], CONTRACT['security'])
        ids = []
        for path, item in CONTRACT['paths'].items():
            for method in ('get', 'post', 'put', 'delete'):
                if method not in item:
                    continue
                operation = item[method]
                ids.append(operation['operationId'])
                if path in ('/openapi.json', '/auth/status', '/auth/login', '/auth/setup', '/auth/recover',
                            '/auth/email/forgot', '/auth/email/preview', '/auth/email/verify', '/auth/email/reset',
                            '/auth/passkeys/login/options', '/auth/passkeys/login/finish', '/auth/passkeys/cancel'):
                    self.assertEqual([], operation['security'])
                    continue
                if path == '/admin/instance' or path.startswith('/admin/instance/'):
                    self.assertEqual([{'browserSession': [], 'instanceDownloadGrant': []}] if path == '/admin/instance/operations/{id}/content' else [{'browserSession': []}], operation['security'])
                else:
                    self.assertNotIn('security', operation)
                self.assertEqual(('write' if path.startswith('/admin/') else 'read') if method == 'get' else ('read' if path in ('/auth/logout', '/auth/token-login') else 'write'),
                                 operation['x-required-permission'])
                self.assertIn('401', operation['responses'])
                self.assertIn('403', operation['responses'])
                for parameter in item.get('parameters', []) + operation.get('parameters', []):
                    if '$ref' in parameter:
                        parameter = CONTRACT['components']['parameters'][parameter['$ref'].split('/')[-1]]
                    self.assertNotEqual('ownerId', parameter['name'])
        self.assertEqual(len(ids), len(set(ids)))

    def test_owner_and_version_injection_are_rejected(self):
        inputs = {
            'ProjectInput': {'name': 'Project'},
            'TaskInput': {'summary': 'Task', 'projectId': None, 'parentTaskId': None, 'url': None},
            'LabelInput': {'name': 'Billable', 'color': '#19ABcd'},
            'ActivityInput': {'taskId': ID, 'start': '2026-10-12T08:00:00.123456789Z',
                              'end': None, 'summary': '', 'labelIds': []},
            'StartActivityInput': {'taskId': ID, 'summary': '', 'labelIds': [],
                                   'expectedActiveId': None, 'expectedActiveVersion': None},
            'ProfileInput': {'zoneId': 'Europe/Oslo'},
            'UndoInput': {},
        }
        for name, body in inputs.items():
            with self.subTest(schema=name):
                validator(name).validate(body)
                for field, value in [('ownerId', 'other'), ('version', 100), ('id', ID), ('manual', False)]:
                    self.assertFalse(validator(name).is_valid({**body, field: value}))
                for field in body:
                    missing = dict(body)
                    del missing[field]
                    self.assertFalse(validator(name).is_valid(missing))

    def test_locale_is_optional_nullable_and_restricted_to_supported_regions(self):
        for locale in (None, 'en-GB', 'en-US', 'nb-NO'):
            validator('ProfileInput').validate({'zoneId': 'Europe/Oslo', 'locale': locale})
        validator('ProfileInput').validate({'zoneId': 'Europe/Oslo'})
        for locale in ('en', 'no-NO', 'de-DE', '', '<script>', 1, [], {}):
            self.assertFalse(validator('ProfileInput').is_valid({'zoneId': 'Europe/Oslo', 'locale': locale}))
        for schema in ('Profile', 'ProfileInput', 'AuthSession'):
            self.assertNotIn('locale', CONTRACT['components']['schemas'][schema].get('required', []))

    def test_typography_is_an_optional_nullable_bounded_profile_preference(self):
        for css in (None, ':root { --font-base: 18px; }', 'x' * 65536):
            validator('ProfileInput').validate({'zoneId': 'Europe/Oslo', 'typographyCss': css})
        validator('ProfileInput').validate({'zoneId': 'Europe/Oslo'})
        for css in (1, [], {}, 'x' * 65537):
            self.assertFalse(validator('ProfileInput').is_valid({'zoneId': 'Europe/Oslo', 'typographyCss': css}))

    def test_optional_project_icons_are_bounded_metadata(self):
        for icon in ('code', 'globe', 'hammer', 'rocket', 'airplane-engines', 'calendar3', 'phone', None):
            validator('ProjectInput').validate({'name': 'Project', 'icon': icon})
            validator('TransferProject').validate({'id': ID, 'name': 'Project', 'icon': icon})
        validator('ProjectInput').validate({'name': 'Earlier client'})
        for icon in ('', 'unknown', 'gavel', 'mobile', 'chart', 'dragon', '<svg onload=alert(1)>', 'https://example.invalid/icon.svg', 1, {}, []):
            self.assertFalse(validator('ProjectInput').is_valid({'name': 'Project', 'icon': icon}))

    def test_atomic_provider_linking_is_available_at_task_creation(self):
        body = {'summary': 'Jira issue', 'projectId': None, 'parentTaskId': None, 'url': None}
        validator('TaskCreateInput').validate(body)
        reference = {'providerId': 'jira', 'repositoryId': 'https://jira.invalid',
                     'externalId': '123', 'externalUrl': None}
        validator('TaskCreateInput').validate({**body, 'externalReferences': [reference]})
        self.assertFalse(validator('TaskCreateInput').is_valid({**body, 'externalReferences': [reference, reference]}))
        self.assertFalse(validator('TaskInput').is_valid({**body, 'externalReferences': [reference]}))
        self.assertFalse(validator('TaskCreateInput').is_valid({**body, 'ownerId': 'other'}))

    def test_provider_identity_replacement_retains_typed_aliases(self):
        old = {'providerId': 'microsoft', 'repositoryId': 'account/list-a', 'externalId': 'old'}
        new = {'providerId': 'microsoft', 'repositoryId': 'account/list-b', 'externalId': 'new', 'externalUrl': None}
        validator('ExternalReferenceReplacementInput').validate({'previous': old, 'current': new})
        self.assertFalse(validator('ExternalReferenceReplacementInput').is_valid({'previous': {**old, 'url': 'wrong'}, 'current': new}))
        self.assertFalse(validator('TaskCreateInput').is_valid({'summary': 'Task', 'projectId': None, 'parentTaskId': None, 'url': None, 'externalAliases': [old, old]}))
        self.assertEqual('replaceExternalReference', CONTRACT['paths']['/tasks/{id}/external-references/replace']['put']['operationId'])

    def test_recurrence_rule_and_occurrence_edits_are_distinct(self):
        day={'kind':'DATE','date':'2026-10-26'}
        series={'rule':'FREQ=WEEKLY;BYDAY=MO','end':'COUNT','until':None,'count':8}
        occurrence={'original':day,'movedTo':None,'state':'COMPLETED','completedAt':'2026-10-26T12:00:00Z'}
        validator('TaskRecurrence').validate({'series':series,'occurrences':[occurrence]})
        self.assertFalse(validator('TaskSeries').is_valid({**series,'until':day}))
        self.assertFalse(validator('TaskSeries').is_valid({**series,'rule':'FREQ=WEEKLY;COUNT=8'}))
        self.assertEqual('updateTaskRecurrence',CONTRACT['paths']['/tasks/{id}/recurrence']['put']['operationId'])
        self.assertEqual('updateTaskOccurrences',CONTRACT['paths']['/tasks/{id}/occurrences']['put']['operationId'])

    def test_reminder_kinds_do_not_collapse_into_due_dates(self):
        base={'id':ID}
        examples=[{'kind':'ABSOLUTE','at':{'kind':'DATE_TIME','date':'2026-10-26','time':'09:00:00','timeZone':'Europe/Oslo'}},
                  {'kind':'RELATIVE','anchor':'DUE','offsetMinutes':30},
                  {'kind':'LOCATION','latitude':59.9,'longitude':10.7,'radiusMeters':100,'transition':'ARRIVE'},
                  {'kind':'CAR','event':'DISCONNECT'}, {'kind':'MESSAGE','contactKey':'contact-1'}]
        for example in examples:
            validator('TaskReminder').validate({**base,**example})
        self.assertFalse(validator('TaskReminder').is_valid({**base,'kind':'LOCATION','at':examples[0]['at']}))
        self.assertFalse(validator('TaskReminder').is_valid({**base,'kind':'ABSOLUTE','at':{'kind':'DATE','date':'2026-10-26'}}))
        self.assertEqual('updateTaskReminders',CONTRACT['paths']['/tasks/{id}/reminders']['put']['operationId'])

    def test_connection_capabilities_are_versioned_and_field_scoped(self):
        field={'readable':True,'writable':False,'deletable':False,'note':'Read-only source'}
        body={'version':1,'providerApiVersion':'v1.0','fields':{'linkedResources':field}}
        validator('TaskCapabilities').validate(body)
        self.assertFalse(validator('TaskCapabilities').is_valid({**body,'fields':{'bad key':field}}))
        self.assertFalse(validator('TaskCapabilities').is_valid({**body,'fields':{'linkedResources':{**field,'ownerId':'other'}}}))
        self.assertEqual('updateTaskConnectionCapabilities',CONTRACT['paths']['/task-connections/{id}/capabilities']['put']['operationId'])

    def test_sync_preview_is_bounded_and_uses_field_presence(self):
        identity={'operationId':ID,'providerId':'google','repositoryId':'account/list',
                  'externalId':'remote-1','deleted':False}
        body={'connectionId':ID,'listId':ID,'sourceState':'HEALTHY','scanComplete':False,
              'items':[{**identity,'fields':{'summary':'Import','completedAt':None}}]}
        validator('TaskSyncPreviewInput').validate(body)
        self.assertFalse(validator('TaskSyncPreviewInput').is_valid({**body,'items':[{**identity,'fields':{'accessToken':'secret'}}]}))
        self.assertFalse(validator('TaskSyncPreviewInput').is_valid({**body,'items':body['items']*101}))
        self.assertFalse(validator('TaskSyncPreviewInput').is_valid({**body,'ownerId':'other'}))
        self.assertEqual('previewTaskSync',CONTRACT['paths']['/task-sync/preview']['post']['operationId'])

    def test_sync_import_uses_stable_provider_identity_and_operation_receipt(self):
        item={'operationId':ID,'providerId':'google','repositoryId':'account/list','externalId':'remote-1',
              'deleted':False,'fields':{'summary':'Imported','status':'NOT_STARTED','completedAt':None}}
        body={'connectionId':ID,'listId':ID,'sourceState':'HEALTHY','item':item}
        validator('TaskSyncImportInput').validate(body)
        self.assertFalse(validator('TaskSyncImportInput').is_valid({**body,'item':{**item,'fields':{'token':'secret'}}}))
        self.assertEqual('importTaskSyncItem',CONTRACT['paths']['/task-sync/import']['post']['operationId'])

    def test_sync_apply_requires_conditional_task_version(self):
        item={'operationId':ID,'providerId':'google','repositoryId':'account/list','externalId':'remote-1',
              'deleted':False,'fields':{'status':'COMPLETED','completedAt':'2026-10-26T12:00:00Z'}}
        validator('TaskSyncApplyInput').validate({'connectionId':ID,'listId':ID,'sourceState':'HEALTHY','item':item})
        operation=CONTRACT['paths']['/task-sync/apply']['post']
        self.assertEqual('applyTaskSyncItem',operation['operationId'])
        self.assertIn({'$ref':'#/components/parameters/IfMatch'},operation['parameters'])

    def test_sync_export_preview_reports_capability_gaps(self):
        body={'connectionId':ID,'listId':ID,'taskId':ID,'providerId':'google',
              'repositoryId':'account/list','externalId':'remote-1'}
        validator('TaskSyncExportInput').validate(body)
        self.assertFalse(validator('TaskSyncExportInput').is_valid({**body,'ownerId':'other'}))
        self.assertEqual('previewTaskSyncExport',CONTRACT['paths']['/task-sync/export-preview']['post']['operationId'])

    def test_task_tags_categories_and_provider_links_are_distinct(self):
        link={'id':ID,'kind':'PROVIDER_SOURCE','url':'https://tasks.google.com/task/1',
              'title':'Original task','providerId':'google','remoteId':None}
        body={'tags':['Personal'],'categories':['Blue Category'],'links':[link]}
        validator('TaskMetadata').validate(body)
        self.assertFalse(validator('TaskMetadata').is_valid({**body,'tags':['Personal','Personal']}))
        self.assertFalse(validator('TaskLink').is_valid({**link,'url':'javascript:alert(1)'}))
        self.assertEqual('updateTaskMetadata',CONTRACT['paths']['/tasks/{id}/metadata']['put']['operationId'])

    def test_task_sync_metadata_uses_component_presence_without_weakening_full_metadata_writes(self):
        for value in ({'categories':['Work']},{'tags':[]},{'links':[]},{}):
            validator('TaskSyncFields').validate({'metadata':value})
        for value in ({'categories':None},{'unknown':[]},{'tags':['Duplicate','Duplicate']}):
            self.assertFalse(validator('TaskSyncFields').is_valid({'metadata':value}))
        self.assertFalse(validator('TaskMetadata').is_valid({'categories':['Work']}))
        for field in ('metadata.tags','metadata.categories','metadata.links'):
            validator('TaskSyncFieldDecision').validate({'field':field,'outcome':'REMOTE_ONLY'})
            validator('TaskSyncExportWarning').validate({'field':field,'reason':'NOT_WRITABLE'})

    def test_task_planning_has_a_date_only_schedule_and_conditional_update_contract(self):
        body = {'summary': 'Review', 'projectId': None, 'parentTaskId': None, 'url': None,
                'status': 'COMPLETED', 'scheduledDate': '2026-10-26', 'completedAt': '2026-10-26T11:12:13Z'}
        validator('TaskCreateInput').validate(body)
        validator('TaskPlanningInput').validate({key: body[key] for key in ('status', 'scheduledDate', 'completedAt')})
        self.assertFalse(validator('TaskPlanningInput').is_valid({'status': 'COMPLETED', 'scheduledDate': None}))
        self.assertFalse(validator('TaskPlanningInput').is_valid({'status': 'UNKNOWN', 'scheduledDate': None, 'completedAt': None}))
        self.assertFalse(validator('TaskPlanningInput').is_valid({'status': 'NOT_STARTED', 'scheduledDate': '2026-02-30', 'completedAt': None}))
        self.assertEqual('updateTaskPlanning', CONTRACT['paths']['/tasks/{id}/planning']['put']['operationId'])

    def test_task_checklist_items_are_distinct_from_subtasks(self):
        item={'id':'e5fb0a24-7713-4e73-9e5c-bdf80a0180a5','text':'Review','completed':False,'completedAt':None,'position':0}
        validator('TaskChecklistInput').validate({'items':[item]})
        self.assertFalse(validator('TaskChecklistInput').is_valid({'items':[{**item,'completedAt':'2026-10-26T11:12:13Z','position':-1}]}))
        self.assertFalse(validator('TaskChecklistInput').is_valid({'items':[{**item,'parentTaskId':item['id']}]}))
        self.assertEqual('updateTaskChecklist',CONTRACT['paths']['/tasks/{id}/checklist']['put']['operationId'])

    def test_task_timing_distinguishes_civil_dates_from_zoned_wall_times(self):
        date={'kind':'DATE','date':'2026-03-29'}
        wall={'kind':'DATE_TIME','date':'2026-03-29','time':'02:30','timeZone':'Europe/Oslo'}
        validator('TaskTimingInput').validate({'start':date,'due':wall})
        self.assertFalse(validator('TaskTimingInput').is_valid({'start':date,'due':{**wall,'timeZone':None}}))
        self.assertFalse(validator('TaskTimingInput').is_valid({'start':{**date,'time':'00:00'},'due':None}))
        self.assertFalse(validator('TaskTimingInput').is_valid({'start':date}))
        self.assertEqual('updateTaskTiming',CONTRACT['paths']['/tasks/{id}/timing']['put']['operationId'])

    def test_task_importance_keeps_priority_flag_and_urgency_separate(self):
        value={'priority':'HIGH','flagged':True,'urgent':False}
        validator('TaskImportanceInput').validate(value)
        self.assertFalse(validator('TaskImportanceInput').is_valid({**value,'priority':'URGENT'}))
        self.assertFalse(validator('TaskImportanceInput').is_valid({**value,'flagged':None}))
        self.assertFalse(validator('TaskImportanceInput').is_valid({'priority':'HIGH','flagged':True}))
        self.assertEqual('updateTaskImportance',CONTRACT['paths']['/tasks/{id}/importance']['put']['operationId'])

    def test_task_body_has_explicit_format_and_clear_content(self):
        validator('TaskBodyInput').validate({'format':'TEXT','content':''})
        validator('TaskBodyInput').validate({'format':'HTML','content':'<p>Notes</p>'})
        self.assertFalse(validator('TaskBodyInput').is_valid({'format':'MARKDOWN','content':'Notes'}))
        self.assertFalse(validator('TaskBodyInput').is_valid({'format':'HTML','content':None}))
        self.assertFalse(validator('TaskBodyInput').is_valid({'format':'TEXT'}))
        self.assertEqual('updateTaskBody',CONTRACT['paths']['/tasks/{id}/body']['put']['operationId'])

    def test_external_source_has_per_reference_timestamps_and_remote_versions(self):
        source={'createdAt':'2026-10-01T10:00:00Z','modifiedAt':None,'remoteEtag':'"remote"','remoteRevision':None}
        value={'providerId':'google','repositoryId':'account/list','externalId':'item','source':source}
        validator('ExternalTaskSourceInput').validate(value)
        self.assertFalse(validator('ExternalTaskSourceInput').is_valid({**value,'source':{**source,'remoteEtag':42}}))
        self.assertFalse(validator('ExternalTaskSourceInput').is_valid({**value,'source':{**source,'remoteRevision':''}}))
        self.assertFalse(validator('ExternalTaskSourceInput').is_valid({**value,'source':{'createdAt':None}}))
        self.assertEqual('updateExternalTaskSource',CONTRACT['paths']['/tasks/{id}/external-references/source']['put']['operationId'])

    def test_last_common_baseline_is_versioned_and_scoped_to_normalized_fields(self):
        source={'createdAt':None,'modifiedAt':None,'remoteEtag':'"r1"','remoteRevision':None}
        baseline={'version':1,'capturedAt':'2026-10-26T10:00:00Z','fields':{'summary':'Call customer','status':'NOT_STARTED'}}
        value={'providerId':'google','repositoryId':'account/list','externalId':'item','source':source,'baseline':baseline}
        validator('ExternalTaskSyncStateInput').validate(value)
        validator('ExternalTaskSyncStateInput').validate({**value,'baseline':None})
        self.assertFalse(validator('ExternalTaskSyncStateInput').is_valid({**value,'baseline':{**baseline,'version':0}}))
        self.assertFalse(validator('ExternalTaskSyncStateInput').is_valid({**value,'baseline':{**baseline,'fields':{'accessToken':'secret'}}}))
        self.assertEqual('updateExternalTaskSyncState',CONTRACT['paths']['/tasks/{id}/external-references/sync-state']['put']['operationId'])

    def test_explicit_local_task_deletions_have_reconcilable_tombstones(self):
        tombstone={'ownerId':'owner','id':ID,'taskId':ID,'version':0,'taskVersion':2,'deletedAt':'2026-10-26T10:00:00Z',
                   'reason':'LOCAL_DELETED','externalReferences':[{'providerId':'google','repositoryId':'account/list','externalId':'item'}]}
        validator('TaskTombstone').validate(tombstone)
        self.assertFalse(validator('TaskTombstone').is_valid({**tombstone,'reason':'REMOTE_DELETED'}))
        self.assertEqual('listTaskTombstones',CONTRACT['paths']['/task-tombstones']['get']['operationId'])
        self.assertEqual('findTaskTombstoneByExternalReference',CONTRACT['paths']['/task-tombstones/by-external-reference']['get']['operationId'])

    def test_linked_task_tombstones_are_optional_in_legacy_transfers(self):
        tombstone={'id':ID,'taskId':ID,'taskVersion':2,'deletedAt':'2026-10-26T10:00:00Z',
                   'reason':'LOCAL_DELETED','externalReferences':[{'providerId':'google','repositoryId':'account/list','externalId':'item'}]}
        validator('TransferTaskTombstone').validate(tombstone)
        # A native task can be deleted before creation supplies a provider identity.
        validator('TransferTaskTombstone').validate({**tombstone,'externalReferences':[]})
        self.assertIn('taskTombstones',CONTRACT['components']['schemas']['TransferSnapshot']['properties'])
        self.assertNotIn('taskTombstones',CONTRACT['components']['schemas']['TransferSnapshot']['required'])

    def test_provider_connections_and_lists_keep_remote_identity_separate_from_projects(self):
        connection={'providerId':'google','remoteAccountId':'account-1','name':'Personal',
                    'readable':True,'writable':False,'enabled':True}
        task_list={'connectionId':ID,'remoteListId':'list-1','name':'Tasks','kind':'STANDARD',
                   'readable':True,'writable':False,'shared':False,'owner':True,'present':True,'position':0}
        validator('TaskConnectionCreateInput').validate(connection)
        validator('TaskListCreateInput').validate(task_list)
        self.assertFalse(validator('TaskListCreateInput').is_valid({**task_list,'kind':'PROJECT'}))
        self.assertFalse(validator('TaskListCreateInput').is_valid({**task_list,'position':-1}))
        self.assertFalse(validator('TaskConnectionCreateInput').is_valid({**connection,'accessToken':'secret'}))
        self.assertEqual('listTaskLists',CONTRACT['paths']['/task-lists']['get']['operationId'])
        reference={'providerId':'google','repositoryId':'account/list','externalId':'task-1',
                   'externalUrl':None,'taskListId':ID}
        validator('ExternalReference').validate(reference)
        self.assertFalse(validator('ExternalReference').is_valid({**reference,'taskListId':'not-a-uuid'}))
        validator('ExternalReference').validate({**reference,'sectionId':ID})
        self.assertFalse(validator('ExternalReference').is_valid({**reference,'sectionId':'not-a-uuid'}))
        location={'providerId':'google','repositoryId':'account/list','externalId':'task-1',
                  'taskListId':ID,'sectionId':ID}
        validator('ExternalTaskLocationInput').validate(location)
        validator('ExternalTaskLocationInput').validate({**location,'taskListId':None,'sectionId':None})
        self.assertFalse(validator('ExternalTaskLocationInput').is_valid({**location,'sectionId':'invalid'}))
        self.assertEqual('updateExternalTaskLocation',CONTRACT['paths']['/tasks/{id}/external-references/location']['put']['operationId'])
        assignment={'assigneeId':'person-1','sourceId':'document-1','sourceUrl':'https://example.test/1','writable':False}
        validator('TaskAssignment').validate(assignment)
        self.assertFalse(validator('TaskAssignment').is_valid({'writable':False}))
        validator('ExternalReference').validate({**reference,'assignment':assignment})
        validator('ExternalTaskAssignmentInput').validate({'providerId':'google','repositoryId':'account/list',
            'externalId':'task-1','assignment':None})
        self.assertEqual('updateExternalTaskAssignment',CONTRACT['paths']['/tasks/{id}/external-references/assignment']['put']['operationId'])

    def test_provider_list_sections_are_distinct_from_projects_and_grocery_categories(self):
        section={'taskListId':ID,'remoteSectionId':'produce','name':'Produce','kind':'GROCERY_CATEGORY',
                 'position':2,'present':True,'writable':False}
        validator('TaskListSectionCreateInput').validate(section)
        self.assertFalse(validator('TaskListSectionCreateInput').is_valid({**section,'kind':'PROJECT'}))
        self.assertFalse(validator('TaskListSectionCreateInput').is_valid({**section,'position':-1}))
        self.assertEqual('createTaskListSection',CONTRACT['paths']['/task-list-sections']['post']['operationId'])
        self.assertEqual('listTaskListSections',CONTRACT['paths']['/task-list-sections']['get']['operationId'])
        transferred={'id':ID,**section}
        validator('TransferTaskListSection').validate(transferred)
        self.assertIn('taskListSections',CONTRACT['components']['schemas']['TransferSnapshot']['properties'])
        self.assertNotIn('taskListSections',CONTRACT['components']['schemas']['TransferSnapshot']['required'])

    def test_shared_list_participants_are_distinct_from_account_access(self):
        sharing={'remoteOwnerId':'owner-1','participants':[
            {'remotePrincipalId':'owner-1','displayName':'Alex','role':'OWNER'},
            {'remotePrincipalId':'member-2','role':'VIEWER'}]}
        validator('TaskListSharing').validate(sharing)
        self.assertFalse(validator('TaskListSharing').is_valid({'participants':[
            {'remotePrincipalId':'member-2','role':'ADMIN'}]}))
        self.assertEqual('updateTaskListSharing',CONTRACT['paths']['/task-lists/{id}/sharing']['put']['operationId'])
        self.assertIn('sharing',CONTRACT['components']['schemas']['TransferTaskList']['properties'])

    def test_task_attachments_have_bounded_content_and_separate_metadata_pages(self):
        data={'fileName':'note.txt','contentType':'text/plain','bytes':4,
              'sha256':'a'*64,'data':'dGVzdA==','providerId':'apple','remoteId':'attachment-1'}
        validator('TaskAttachmentInput').validate(data)
        self.assertFalse(validator('TaskAttachmentInput').is_valid({**data,'bytes':1048577}))
        self.assertFalse(validator('TaskAttachmentInput').is_valid({**data,'remoteId':None}))
        self.assertNotIn('data',CONTRACT['components']['schemas']['TaskAttachmentSummary']['properties'])
        self.assertEqual('downloadTaskAttachmentContent',CONTRACT['paths']['/tasks/{taskId}/attachments/{id}/content']['get']['operationId'])
        transferred={'id':ID,'taskId':ID,**data}
        validator('TransferTaskAttachment').validate(transferred)
        self.assertIn('taskAttachments',CONTRACT['components']['schemas']['TransferSnapshot']['properties'])
        self.assertNotIn('taskAttachments',CONTRACT['components']['schemas']['TransferSnapshot']['required'])

    def test_task_sibling_order_is_a_conditional_section(self):
        validator('TaskOrderInput').validate({'siblingOrder':7})
        self.assertFalse(validator('TaskOrderInput').is_valid({'siblingOrder':-1}))
        self.assertFalse(validator('TaskOrderInput').is_valid({'siblingOrder':7,'unknown':True}))
        self.assertEqual('updateTaskOrder',CONTRACT['paths']['/tasks/{id}/order']['put']['operationId'])

    def test_provider_data_is_versioned_and_explicitly_clearable(self):
        envelope={'namespace':'google.tasks','version':1,'payload':{'future':{'nested':[1,True,None]}}}
        validator('ExternalTaskProviderData').validate(envelope)
        self.assertFalse(validator('ExternalTaskProviderData').is_valid({**envelope,'version':0}))
        self.assertFalse(validator('ExternalTaskProviderData').is_valid({**envelope,'namespace':'Google Tasks'}))
        command={'providerId':'google','repositoryId':'account/list','externalId':'item','providerData':envelope}
        validator('ExternalTaskProviderDataInput').validate(command)
        validator('ExternalTaskProviderDataInput').validate({**command,'providerData':None})
        self.assertEqual('updateExternalTaskProviderData',CONTRACT['paths']['/tasks/{id}/external-references/provider-data']['put']['operationId'])

    def test_sync_cursors_are_opaque_per_connection_or_list(self):
        value={'connectionId':ID,'listId':None,'mode':'INITIAL','cursor':None,
               'lastObservedAt':None,'lastCompleteAt':None}
        validator('TaskSyncCursorCreateInput').validate(value)
        validator('TaskSyncCursorCreateInput').validate({**value,'listId':ID,'mode':'INCREMENTAL','cursor':'opaque-state'})
        self.assertFalse(validator('TaskSyncCursorCreateInput').is_valid({**value,'cursor':'x'*32769}))
        self.assertFalse(validator('TaskSyncCursorCreateInput').is_valid({**value,'mode':'DELETE_ALL'}))
        self.assertEqual('listTaskSyncCursors',CONTRACT['paths']['/task-sync-cursors']['get']['operationId'])

    def test_timestamp_precision_and_zone_boundary(self):
        for value in ['2026-03-29T00:00:00Z', '2026-03-29T00:00:00.123456789Z']:
            validator('Instant').validate(value)
        for value in ['2026-03-29T02:00:00+02:00', '2026-03-29T02:00:00',
                      '2026-02-30T00:00:00Z', '2026-03-29T00:00:00.1234567890Z']:
            self.assertFalse(validator('Instant').is_valid(value), value)
        for duration in ['PT0S', 'PT23H', 'PT25H', 'PT0.000000001S']:
            validator('Duration').validate(duration)
        for duration in ['-PT1S', 'PT', 'P1DT', 'PT0.1234567890S']:
            self.assertFalse(validator('Duration').is_valid(duration))

    def test_bad_colors_blank_names_duplicate_labels(self):
        for color in ['blue', '#FFAA', '#FFAA0000', 'FFAA00']:
            self.assertFalse(validator('Color').is_valid(color))
        for name in ['', '   ', '\n\t']:
            self.assertFalse(validator('Name').is_valid(name))
        body = {'taskId': ID, 'start': '2026-10-12T08:00:00Z', 'end': None,
                'summary': '', 'labelIds': [ID, ID]}
        self.assertFalse(validator('ActivityInput').is_valid(body))
        body['labelIds'] = [ID]
        validator('ActivityInput').validate(body)

    def test_versioned_mutations_and_durable_commands(self):
        for path, item in CONTRACT['paths'].items():
            for method in ('put', 'delete'):
                # Chunks have immutable content. The prepared archive ID is
                # itself a version, so a stale delete cannot remove a replacement.
                if method in item and path not in ('/auth/tokens/{id}', '/data/account/uploads/{id}/chunks/{index}', '/admin/instance/uploads/{id}/content', '/data/account/prepared-archive/{id}'):
                    op = item[method]
                    if path == '/journal-assets/{filename}' and method == 'put':
                        self.assertIn({'$ref': '#/components/parameters/IfMatchOptional'}, op['parameters'])
                        self.assertIn({'$ref': '#/components/parameters/IfNoneMatchStar'}, op['parameters'])
                    elif path == '/notes/files' and method == 'put':
                        self.assertIn({'$ref': '#/components/parameters/IfNoneMatchStarRequired'}, op['parameters'])
                        self.assertTrue(CONTRACT['components']['parameters']['IfNoneMatchStarRequired']['required'])
                        self.assertEqual({'const': '*'}, CONTRACT['components']['parameters']['IfNoneMatchStarRequired']['schema'])
                    else:
                        self.assertIn({'$ref': '#/components/parameters/IfMatch'}, op['parameters'])
                    self.assertIn('412', op['responses'])
                    self.assertIn('428', op['responses'])
        for path in ['/activities/start', '/activities/{id}/stop', '/work-sessions/start', '/work-sessions/{id}/stop', '/data/import']:
            self.assertIn({'$ref': '#/components/parameters/IdempotencyKey'},
                          CONTRACT['paths'][path]['post']['parameters'])
            self.assertIn('409', CONTRACT['paths'][path]['post']['responses'])
        schema = CONTRACT['components']['parameters']['IfMatch']['schema']
        check = Draft202012Validator(schema)
        for tag in ['"0"', '"12"']:
            check.validate(tag)
        for tag in ['*', 'W/"1"', '""', '1', '"1", "2"', '"space tag"']:
            self.assertFalse(check.is_valid(tag), tag)

    def test_specified_problem_responses_are_valid(self):
        for status, response in CONTRACT['components']['responses'].items():
            example = response['content']['application/problem+json']['example']
            validator('Problem').validate(example)
            self.assertEqual(int(status), example['status'])
        validator('Problem').validate({'type': 'urn:timekeeper:problem:future',
                                       'title': 'Future problem', 'status': 409,
                                       'code': 'FUTURE_CONFLICT', 'futureField': True})
        self.assertIn('WWW-Authenticate', CONTRACT['components']['responses']['401']['headers'])

    def test_new_response_fields_are_compatible(self):
        value = {'id': ID, 'ownerId': 'alice', 'version': 0, 'name': 'Project', 'clientId': ID,
                 'futureField': {'value': 1}}
        validator('Project').validate(value)
        self.assertFalse(validator('ProjectInput').is_valid({'name': 'Project', 'futureField': 1}))
        validator('ExternalReferenceSnapshot').validate({'providerId': 'jira',
            'repositoryId': 'https://jira.invalid', 'externalId': '123',
            'externalUrl': None, 'futureField': True})
        for version in [-1, 1.5, 9007199254740992]:
            self.assertFalse(validator('Version').is_valid(version))

    def test_portable_snapshot_rejects_owner_and_persistence_fields(self):
        value = {'format': 'timekeeper-domain-v1', 'zoneId': 'UTC',
                 'projects': [{'id': ID, 'name': 'Project'}], 'tasks': [],
                 'labels': [], 'activities': []}
        validator('TransferSnapshot').validate(value)
        for field in ['ownerId', 'version', 'persistenceContext', 'databaseTable']:
            changed = copy.deepcopy(value)
            changed['projects'][0][field] = 'injected'
            self.assertFalse(validator('TransferSnapshot').is_valid(changed))
        changed = copy.deepcopy(value)
        changed['format'] = 'legacy-h2'
        self.assertFalse(validator('TransferSnapshot').is_valid(changed))

    def test_client_graph_is_required_and_summary_replaces_titles_in_v3_transfer(self):
        value = {'format': 'timekeeper-domain-v3', 'zoneId': 'UTC',
                 'clients': [{'id': ID, 'name': 'Client', 'color': '#ffdd88'}],
                 'projects': [{'id': ID, 'name': 'Project', 'clientId': ID}],
                 'tasks': [], 'labels': [], 'activities': [],
                 'workSessions': [{'id': ID, 'clientId': ID, 'title': 'Planning',
                                   'summary': '', 'start': '2025-10-20T08:00:00Z', 'end': None}]}
        validator('TransferSnapshot').validate(value)
        without_title = copy.deepcopy(value)
        del without_title['workSessions'][0]['title']
        validator('TransferSnapshot').validate(without_title)
        for collection, field in [('projects', 'clientId'), ('workSessions', 'clientId')]:
            missing = copy.deepcopy(value)
            del missing[collection][0][field]
            self.assertFalse(validator('TransferSnapshot').is_valid(missing))
        self.assertFalse(validator('ClientInput').is_valid({'name': 'Client', 'color': None}))
        self.assertFalse(validator('WorkSessionInput').is_valid({'start': '2025-10-20T08:00:00Z', 'end': None, 'summary': '', 'clientId': None, 'title': 'Planning'}))
        older = copy.deepcopy(value)
        older['format'] = 'timekeeper-domain-v2'
        self.assertFalse(validator('TransferSnapshot').is_valid(older))

    def test_journal_bodies_are_optional_writes_and_excluded_from_summaries(self):
        for value in [{'text': 'Planning'}, {'body': '\r\n# Notes\r\n\t'}, {'text': '', 'body': ''}]:
            validator('DayNoteInput').validate(value)
        for value in [{}, {'body': None}, {'body': 'private', 'ownerId': 'another'}]:
            self.assertFalse(validator('DayNoteInput').is_valid(value))
        note = {'id': ID, 'ownerId': 'a', 'version': 1, 'date': '2026-10-25',
                'text': '', 'body': '# Private body\n', 'hasBody': True}
        validator('DayNote').validate(note)
        summary = {key: value for key, value in note.items() if key != 'body'}
        validator('DayNoteList').validate({'items': [summary], 'revision': 1})
        self.assertFalse(validator('DayNoteSummary').is_valid(note))
        for value in [{'date': '2026-10-25', 'text': 'Old label'},
                      {'date': '2026-10-25', 'text': '', 'body': '\n\t'}]:
            validator('ArchiveDayNote').validate(value)
        self.assertFalse(validator('ArchiveDayNote').is_valid({'date': '2026-10-25', 'text': '', 'body': ''}))
        validator('ArchiveDayNote').validate({'date': '2026-10-25', 'text': '', 'body': '', 'markdown': ''})
        validator('ArchiveJournalAsset').validate({'filename': 'photo.png', 'data': 'AQID'})
        self.assertFalse(validator('ArchiveJournalAsset').is_valid({'filename': '../photo.png', 'data': 'AQID'}))
        for path in ['2026-10-27.md', '2026-W44.md', 'assets/photo.png', f'assets/task attachments/{ID}.bin']:
            validator('ArchiveJournalFile').validate({'path': path, 'bytes': 0, 'sha256': 'a' * 64})
        for path in ['../outside', '/absolute.md', 'assets/../outside', 'assets/nested/file.png']:
            self.assertFalse(validator('ArchiveJournalFile').is_valid({'path': path, 'bytes': 0, 'sha256': 'a' * 64}))

    def test_diagnostic_history_rejects_body_and_credential_fields(self):
        event={'id':ID,'sequence':1,'occurredAt':'2026-10-28T00:00:00Z','resource':'LABEL','operation':'CREATE',
               'source':'REST_LABEL','previousNoteVersion':0,'noteVersion':0,'previousLabelVersion':0,'labelVersion':1,
               'previousLabel':'','newLabel':'Planning','hadBody':False,'hasBody':False,'noteDeleted':False,
               'previousModifiedAt':None,'changedFields':['text','presence'],
               'client':{'authentication':'API_TOKEN','tokenId':ID},'build':{'version':'2.0.0','commit':None,'dirty':False}}
        validator('DayNoteHistoryEvent').validate(event)
        for field in ['body','markdown','digest','csrf','token']:
            invalid=copy.deepcopy(event);invalid[field]='private'
            self.assertFalse(validator('DayNoteHistoryEvent').is_valid(invalid))
        invalid=copy.deepcopy(event);invalid['client']['digest']='secret hash'
        self.assertFalse(validator('DayNoteHistoryEvent').is_valid(invalid))
        self.assertEqual('read',CONTRACT['paths']['/day-notes/{date}/history']['get']['x-required-permission'])

    def test_day_entry_commands_validate_only_independently_changed_resources(self):
        for value in [{'text':'Label','labelVersion':0}, {'body':'','noteVersion':2},
                      {'text':'','labelVersion':3,'body':'Note','noteVersion':4}]:
            validator('DayEntryInput').validate(value)
        for value in [{}, {'text':'Missing version'}, {'body':'Missing version'},
                      {'body':'Note','noteVersion':1,'labelVersion':2}, {'text':'Label','labelVersion':None}]:
            self.assertFalse(validator('DayEntryInput').is_valid(value))
        validator('DayLabelInput').validate({'text':''})
        self.assertFalse(validator('DayNoteContentInput').is_valid({'body':'Note','text':'Unrelated label'}))

    def test_every_reference_and_relation_workflow_is_present(self):
        expected = {
            'listDayNotes', 'getDayNote', 'saveDayNote', 'deleteDayNote',
            'listDayLabels', 'getDayLabel', 'saveDayLabel', 'clearDayLabel',
            'getDayNoteHistory', 'getDayNoteContent', 'saveDayNoteContent', 'deleteDayNoteContent', 'getDayEntry', 'editDayEntry',
            'listWeekNotes', 'getWeekNote', 'saveWeekNote', 'deleteWeekNote', 'downloadWeekNote',
            'getJournalAsset', 'putJournalAsset', 'deleteJournalAsset',
            'downloadAccountArchive', 'getPreparedAccountArchive', 'prepareAccountArchive',
            'downloadPreparedAccountArchive', 'deletePreparedAccountArchive', 'createAccountArchiveUpload', 'listPendingAccountArchives',
            'getAccountArchiveUpload', 'writeAccountArchiveChunk', 'discardAccountArchiveUpload',
            'previewAccountArchive', 'restoreAccountArchive', 'listAccountArchiveRestores',
            'createClient', 'updateClient', 'deleteClient', 'getClient', 'listClients',
            'listCalendarSubscriptions', 'getCalendarSubscription', 'createCalendarSubscription', 'updateCalendarSubscription',
            'deleteCalendarSubscription', 'refreshCalendarSubscription', 'listCalendarEvents', 'listCalendarTasks', 'convertCalendarEvent',
            'listTaskProviderConnections', 'getTaskProviderConnection', 'authorizeTaskProvider', 'cancelTaskProviderAuthorization',
            'selectInternetAccountCalendars', 'saveTaskProviderSettings',
            'completeTaskProviderAuthorization', 'selectTaskProviderLists', 'disconnectTaskProvider', 'refreshTaskProvider', 'previewTaskProviderImport', 'approveTaskProviderImport', 'pauseTaskProvider', 'listTaskProviderWrites', 'prepareTaskProviderWrite', 'getTaskProviderWrite', 'confirmTaskProviderWrite', 'cancelTaskProviderWrite', 'checkTaskProviderWrite', 'resolveTaskProviderWrite', 'leaveTaskProviderCreationUnresolved', 'listTaskProviderCreationCandidates', 'identifyTaskProviderCreation', 'listTaskProviderReviews', 'resolveTaskProviderReview', 'listTaskProviderIdentityReviews', 'decideTaskProviderIdentity',
            'createProject', 'updateProject', 'deleteProject', 'getProject', 'listProjects',
            'createTaskConnection', 'updateTaskConnection', 'updateTaskConnectionCapabilities', 'deleteTaskConnection', 'getTaskConnection', 'listTaskConnections',
            'createTaskList', 'updateTaskList', 'updateTaskListSharing', 'updateTaskListProviderData', 'deleteTaskList', 'getTaskList', 'listTaskLists',
            'createTaskListSection', 'updateTaskListSection', 'updateTaskListSectionProviderData', 'deleteTaskListSection', 'getTaskListSection', 'listTaskListSections',
            'createTaskSyncCursor', 'updateTaskSyncCursor', 'deleteTaskSyncCursor', 'getTaskSyncCursor', 'listTaskSyncCursors', 'previewTaskSync', 'importTaskSyncItem', 'applyTaskSyncItem', 'previewTaskSyncExport',
            'getTaskTombstone', 'listTaskTombstones', 'findTaskTombstoneByExternalReference',
            'createTask', 'updateTask', 'updateTaskPlanning', 'updateTaskChecklist', 'updateTaskTiming', 'updateTaskImportance', 'updateTaskBody', 'updateTaskRecurrence', 'updateTaskOccurrences', 'updateTaskReminders', 'updateTaskMetadata', 'updateTaskOrder', 'updateExternalTaskSource', 'updateExternalTaskSyncState', 'updateExternalTaskProviderData', 'deleteTask', 'getTask', 'resolveNoteTask', 'listTasks',
            'listTaskAttachments', 'createTaskAttachment', 'getTaskAttachment', 'updateTaskAttachment', 'deleteTaskAttachment', 'downloadTaskAttachmentContent',
            'linkExternalReference', 'replaceExternalReference', 'updateExternalTaskLocation', 'updateExternalTaskAssignment', 'unlinkExternalReference', 'findTaskByExternalReference',
            'createLabel', 'updateLabel', 'deleteLabel', 'getLabel', 'listLabels',
            'createActivity', 'updateActivity', 'deleteActivity', 'getActivity', 'listActivities',
            'listEventNotes', 'getEventNote', 'saveEventNote', 'deleteEventNote', 'downloadEventNote',
            'getNoteClient', 'updateNoteClient', 'getNoteBookmark', 'updateNoteBookmark', 'listNoteRevisions', 'getNoteRevision', 'deleteNoteRevision', 'getNotesCollection', 'getNotesSettings', 'updateNotesSettings', 'resolveNotePath', 'listNoteEntries', 'listRecentNotes', 'searchNotes', 'getCalendarSearchResult', 'getNotesSearchStatus', 'rebuildNotesSearch', 'getNotesStorage',
            'createNoteFolder', 'createNoteFile', 'getNoteEntry', 'deleteNoteEntry', 'getNoteBytes', 'replaceNoteBytes', 'importNoteBytes', 'moveNoteEntry', 'renameNoteTitle', 'restoreNoteEntry', 'exportNotes',
            'getActiveActivity', 'startActivity', 'stopActivity', 'reportActivities',
            'createWorkSession', 'getWorkSession', 'updateWorkSession', 'deleteWorkSession', 'listWorkSessions',
            'undoWorkSessionChange', 'getActiveWorkSession', 'startWorkSession', 'stopWorkSession', 'associateWorkSession', 'reportWorkSession',
            'getAuthStatus', 'login', 'setupAccount', 'recoverAccount', 'exchangeApiToken', 'getAuthSession', 'logout', 'getAccount', 'updateAccount', 'changePassword', 'listPersonalTokens', 'createPersonalToken', 'revokePersonalToken', 'listUserAccounts', 'createUserAccount', 'getUserAccount', 'updateUserAccount',
            'requestEmailRecovery', 'previewEmailLink', 'verifyRecoveryEmail', 'resetPasswordByEmail', 'getRecoveryEmail', 'changeRecoveryEmail', 'resendRecoveryEmailVerification',
            'passkeyLoginOptions', 'passkeyLogin', 'cancelPasskeyCeremonies', 'listPasskeys', 'passkeyRegistrationOptions', 'registerPasskey',
            'passkeyProofOptions', 'verifyPasskeyProof', 'renamePasskey', 'removePasskey',
            'remarkableStatus', 'pairRemarkable', 'checkRemarkable', 'disconnectRemarkable',
            'remarkableSelection', 'updateRemarkableSelection', 'syncRemarkableNote', 'remarkableSyncStatus', 'requestRemarkableSync',
            'remarkableDiagrams', 'remarkableReview', 'resolveRemarkableReview', 'downloadRemarkableReview',
            'listImportJobs', 'previewTogglImport', 'createTogglImportJob', 'getImportJob', 'listImportItems',
            'previewTogglImportBatch', 'commitTogglImportBatch', 'beginImportUndo', 'previewImportUndoBatch', 'commitImportUndoBatch',
            'synchronizedTaskLists', 'getInstanceBackupSummary', 'createInstanceBackup', 'getInstanceOperation', 'discardInstanceArtifact', 'authorizeInstanceDownload', 'downloadInstanceBackup', 'createInstanceRestoreUpload', 'getInstanceRestoreUpload', 'appendInstanceRestoreUpload', 'validateInstanceRestoreUpload', 'checkInstanceRestoreTarget', 'getInstanceRestoreStage', 'stageInstanceRestore', 'confirmInstanceRestore',
            'getAdministrationSettings', 'getAdministrationInternetAccounts', 'updateAdministrationInternetAccounts', 'updateAdministrationSettings', 'getAdministrationNotesLimits', 'updateAdministrationNotesLimits', 'getProfile', 'updateProfile', 'previewDailyBanner', 'searchWeatherLocations', 'getFocusAreas', 'replaceFocusAreas', 'exportData', 'importData', 'listChanges', 'getOpenApi', 'getServerInformation', 'getTaskSourceNote',
        }
        operations = {v['operationId'] for item in CONTRACT['paths'].values()
                      for key, v in item.items() if key in ('get', 'put', 'post', 'delete')}
        self.assertEqual(expected, operations)


if __name__ == '__main__':
    unittest.main()
