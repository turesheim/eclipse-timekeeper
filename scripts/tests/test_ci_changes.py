"""Regression checks for selective CI, including failed history and skipped gates."""
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
def module(name):
    spec = importlib.util.spec_from_file_location(name, ROOT / 'scripts' / (name + '.py'))
    result = importlib.util.module_from_spec(spec);spec.loader.exec_module(result)
    return result
ci, browser, result = (module(name) for name in ('ci_changes', 'ci_browser', 'ci_result'))


class ChangesTest(unittest.TestCase):
    def test_agent_tooling_has_separate_validation(self):
        for path in ("AGENTS.md", ".codex/hooks.json", ".agents/skills/dagsverk-web/SKILL.md",
                     "scripts/check_dev_environment.py", "scripts/tests/test_check_dev_environment.py",
                     "scripts/remote_preflight.sh", "scripts/setup_linux_builder.sh",
                     "scripts/quality.py", "scripts/agent_hooks.py", "evals/agent/cases.json"):
            with self.subTest(path=path):
                self.assertEqual(ci.validation_jobs([path]), {"code": False, "eclipse": False})
        self.assertEqual(ci.validation_jobs([".codex/hooks.json", "common/Record.java"]),
                         {"code": True, "eclipse": True})

    def test_agent_only_changes_do_not_select_product_jobs(self):
        selected = self.select([".codex/hooks.json", "AGENTS.md"])
        for key in ("code", "server", "web", "api", "eclipse", "remote_eclipse", "containers"):
            self.assertFalse(selected[key], key)

    def test_agent_markdown_does_not_build_the_public_website(self):
        paths = [".agents/skills/dagsverk-change/SKILL.md", "AGENTS.md"]
        self.assertFalse(self.select(paths)["site"])
        self.assertFalse(self.select(paths, {"before": "abc"}, "push", "refs/heads/main")["site"])
        self.assertTrue(self.select(paths + ["docs/user/README.md"])["site"])

    def test_selector_only_changes_keep_tooling_validation_without_product_builds(self):
        paths = ["scripts/ci_changes.py", "scripts/tests/test_ci_changes.py"]
        agent_skill = ".agents/skills/dagsverk-change/SKILL.md"
        checks = ("code", "full", "server", "web", "api", "eclipse",
                  "remote_eclipse", "containers", "site")
        for name, event, ref in (
            ("pull_request", None, "refs/pull/1/merge"),
            ("push", {"before": "abc"}, "refs/heads/main"),
        ):
            for changed in (paths[:1], paths[1:], paths + [agent_skill]):
                selected = self.select(changed, event, name, ref)
                self.assertFalse(any(selected[key] for key in checks), selected)

        for product in ("server/web/src/style.css", "server/app/pom.xml",
                        "common/api/openapi.yaml", ".github/workflows/build.yml", "docs/user/README.md"):
            self.assertEqual(self.select([product]), self.select(paths + [product]))

        event = {"pull_request": {"base": {"sha": "abc"}, "labels": [{"name": "ci:full"}]}}
        self.assertTrue(self.select(paths, event)["full"])

    def test_remarkable_rig_does_not_expand_product_selection(self):
        rig = ['scripts/remarkable/WorkerProbe.java', 'scripts/remarkable/check_panel.mjs',
               'scripts/remarkable/provision_rig.py', 'scripts/tests/test_remarkable_cloud_rig.py']
        endpoint = 'server/app/src/main/java/net/RemarkableText.java'
        for name, event, ref in (('pull_request', None, 'refs/pull/1/merge'),
                                 ('push', {'before': 'abc'}, 'refs/heads/main')):
            self.assertFalse(self.select(rig, event, name, ref)['code'])
            self.assertTrue(self.select(rig + ['docs/user/REMARKABLE.md'], event, name, ref)['site'])
            selected = self.select(rig + [endpoint], event, name, ref)
            self.assertTrue(selected['server_tests'] and selected['api'])
            self.assertEqual(selected['browser_specs'], ['remarkable.spec.js'])
            for other in ('server/app/src/main/java/net/VaultRemarkableStore.java',
                          'scripts/remarkable/requirements.txt', 'scripts/remarkable-release.py',
                          'scripts/ci_result.py', 'pom.xml'):
                self.assertEqual(self.select(rig + [other], event, name, ref),
                                 self.select([other], event, name, ref), other)
        self.assertTrue(ci.jobs_for_paths(rig, override=True)['full'])

    def select(self, paths, event=None, name='pull_request', ref='refs/pull/1/merge'):
        event = event or {'pull_request': {'base': {'sha': 'abc'}}}
        with patch.object(ci.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0, ('\0'.join(paths)+'\0').encode(), b'')):
            return ci.select_jobs(event, name, ref, 'def')

    def test_css_only_builds_fixture_and_layout_suites_without_backend_or_deployment(self):
        selected = self.select(['server/web/src/style.css'])
        for key in ('code', 'server', 'web'):self.assertTrue(selected[key], key)
        for key in ('server_tests', 'api', 'eclipse', 'remote_eclipse', 'containers', 'site', 'full', 'web_full'):self.assertFalse(selected[key], key)
        self.assertEqual(sorted([*ci.LAYOUT_SPECS, 'performance.spec.js']), selected['browser_specs'])
        self.assertFalse(self.select(['server/web/src/markdown.css'])['web_full'])

    def test_feature_and_shared_web_changes(self):
        self.assertEqual(['day-notes.spec.js', 'performance.spec.js', 'today.spec.js'], self.select(['server/web/src/today.js'])['browser_specs'])
        selected = self.select(['server/web/src/markdown-field.js'])
        self.assertTrue(selected['web_full']);self.assertFalse(selected['full'])
        test_only = self.select(['server/web/tests/today.spec.js'])
        self.assertFalse(test_only['server_tests'])
        self.assertEqual(['today.spec.js'], test_only['browser_specs'])
        self.assertEqual(['performance.spec.js'], self.select(['server/web/tests/performance-metrics.js'])['browser_specs'])
        self.assertTrue(self.select(['server/web/tests/acceptance.py'])['web_full'])

    def test_sidebar_pr_combines_startup_feature_layout_and_regression_specs(self):
        paths = ['server/web/src/' + name for name in ('app.js', 'today.js', 'planned-tasks.js', 'style.css')]
        paths += ['server/web/tests/planned-tasks.spec.js', 'server/web/tests/recent-notes.spec.js']
        jobs = self.select(paths)
        for key in ('server_tests', 'api', 'web_full', 'containers', 'remote_eclipse', 'site'):
            self.assertFalse(jobs[key], key)
        self.assertTrue(jobs['server'])
        self.assertTrue(jobs['web'])
        self.assertTrue({'planned-tasks.spec.js', 'recent-notes.spec.js', 'startup.spec.js',
                         'themes.spec.js', 'synchronization.spec.js'} <= set(jobs['browser_specs']))
        self.assertEqual(1, len(self.select(['server/web/src/planned-tasks.js'])['browser_matrix']['include']))
        for extra in ('server/web/src/auth.js', 'server/web/src/mobile/app.js',
                      'server/app/src/main/java/net/ServerStore.java', 'server/deploy/compose.yaml'):
            self.assertTrue(self.select(paths + [extra])['containers'], extra)
        self.assertTrue(self.select(paths + ['server/web/src/unmapped.js'])['web_full'])

    def test_endpoint_and_mixed_changes_keep_server_and_relevant_web_tests(self):
        paths = ['server/app/src/main/java/net/CalendarResource.java',
                 'server/app/src/test/java/net/CalendarHttpTest.java', 'server/web/src/planned-tasks.js']
        jobs = self.select(paths)
        self.assertTrue(jobs['server_tests'] and jobs['api'])
        self.assertFalse(jobs['web_full'] or jobs['containers'])
        self.assertTrue({'calendar.spec.js', 'planned-tasks.spec.js'} <= set(jobs['browser_specs']))
        self.assertTrue(self.select(paths + ['server/app/src/main/java/net/TimekeeperResource.java'])['web_full'])
        self.assertTrue(self.select(paths + ['server/app/src/main/java/net/CalendarStore.java'])['full'])

    def test_contract_only_preserves_interoperability_and_full_override(self):
        paths = ['common/api/openapi.json', 'common/api/tests/test_contract.py']
        jobs = self.select(paths)
        self.assertTrue(jobs['api'] and jobs['server_tests'] and jobs['remote_eclipse'] and jobs['web_full'])
        self.assertFalse(jobs['containers'] or jobs['site'])
        self.assertTrue(ci.jobs_for_paths(paths, override=True)['containers'])
        self.assertTrue(self.select(paths + ['server/app/src/main/java/net/ServerStore.java'])['containers'])

    def test_larger_known_feature_unions_are_selected_without_expanding_to_every_spec(self):
        selected = self.select(['server/web/src/style.css', 'server/web/src/calendar.js'])
        self.assertFalse(selected['web_full']);self.assertEqual(8,len(selected['browser_specs']))
        self.assertEqual(2,len(selected['browser_matrix']['include']))

    def test_only_notebook_codec_prs_focus_server_tests(self):
        source = 'server/app/src/main/java/net/resheim/timekeeper/server/'
        tests = source.replace('/main/', '/test/')
        paths = [source + 'RemarkableText.java', source + 'RemarkableTypeset.java',
                 tests + 'RemarkableTextOrderTest.java', 'scripts/remarkable/FigureProbe.java',
                 'docs/user/REMARKABLE.md']
        selected = self.select(paths)
        self.assertTrue(selected['remarkable_tests'])
        self.assertTrue(selected['server_tests'] and selected['api'])
        self.assertEqual(selected['browser_specs'], ['remarkable.spec.js'])
        for other in ('RemarkableNewFeature.java', 'RemarkableConnections.java', 'RemarkablePublication.java',
                      'VaultCollection.java', 'RemarkableResource.java'):
            self.assertFalse(self.select(paths + [source + other])['remarkable_tests'], other)
        for other in ('server/app/pom.xml', 'server/connect/src/main/java/RemarkableText.java',
                      'server/web/src/notes.js', 'common/api/openapi.json'):
            self.assertFalse(self.select(paths + [other])['remarkable_tests'], other)
        for broader in (self.select(paths, {'before': 'abc'}, 'push', 'refs/heads/main'),
                        ci.jobs_for_paths(paths, override=True), ci.jobs_for_paths(None)):
            self.assertTrue(broader['server_tests'])
            self.assertFalse(broader['remarkable_tests'])

    def test_ordinary_backend_and_sensitive_changes(self):
        selected = self.select(['server/app/src/main/java/net/ProjectResource.java'])
        self.assertTrue(selected['server_tests']);self.assertTrue(selected['api']);self.assertTrue(selected['web_full'])
        self.assertFalse(selected['containers'])
        for path in ('server/app/src/main/java/net/AuthenticationFilter.java',
                     'server/app/src/test/java/net/SchemaTest.java', 'server/app/src/main/resources/application.properties',
                     'server/app/pom.xml', 'server/Dockerfile', 'server/synology/INFO',
                     'server/web/package-lock.json', 'server/web/src/api.js', '.github/workflows/build.yml',
                     'scripts/ci_result.py', 'eclipse/default.target', 'common/api/openapi.yaml', 'unknown/file'):
            with self.subTest(path=path):
                self.assertTrue(self.select([path])['full'])

    def test_sensitive_server_and_tooling_changes_keep_linux_integration_without_desktop_matrix(self):
        for path in ('server/app/src/main/java/net/AuthenticationFilter.java',
                     'server/app/src/main/java/net/VaultDavResource.java',
                     'server/app/src/test/java/net/SchemaTest.java', 'server/app/pom.xml',
                     'server/core-domain/pom.xml', 'common/api/openapi.json', 'server/web/package-lock.json',
                     'common/api/tests/test_contract.py', 'common/api/tests/http_acceptance.py',
                     'common/api/tests/requirements.txt',
                     'server/web/src/api.js', 'server/synology/INFO',
                     '.github/workflows/build.yml', '.github/workflows/server-containers.yml',
                     'scripts/ci_result.py', 'scripts/tests/test_browser_tls_fixture.py'):
            with self.subTest(path=path):
                for name, event, ref in (('pull_request', None, 'refs/pull/1/merge'),
                                         ('push', {'before': 'abc'}, 'refs/heads/main')):
                    selected = self.select([path], event, name, ref)
                    self.assertFalse(selected['eclipse'])
                    for key in ('full', 'remote_eclipse', 'server_tests', 'api', 'web_full'):
                        self.assertTrue(selected[key], key)

    def test_contract_tests_with_server_and_web_changes_keep_linux_checks(self):
        paths = ['common/api/openapi.json', 'common/api/tests/test_contract.py',
                 'server/app/src/main/java/net/RemarkableResource.java', 'server/web/src/remarkable-note.js']
        self.assertEqual(ci.validation_jobs(paths), {'code': True, 'eclipse': False})
        selected = self.select(paths)
        self.assertFalse(selected['eclipse'])
        for key in ('api', 'server_tests', 'remote_eclipse', 'web_full', 'containers'):
            self.assertTrue(selected[key], key)
        self.assertTrue(self.select(paths + ['common/timekeeper-domain/src/Record.java'])['eclipse'])
        self.assertTrue(ci.jobs_for_paths(paths, override=True)['eclipse'])

    def test_desktop_shared_build_inputs_unknown_and_mixed_changes_keep_all_platforms(self):
        for path in ('eclipse/default.target', 'eclipse/net.resheim.eclipse.timekeeper.ui/plugin.xml',
                     'common/timekeeper-domain/pom.xml', 'common/api/openapi.yaml', 'common/api/tests/pom.xml',
                     'pom.xml', 'mvnw', 'mvnw.cmd', '.mvn/wrapper/maven-wrapper.properties', 'unknown/file'):
            with self.subTest(path=path):
                selected = self.select(['server/app/pom.xml', path])
                self.assertTrue(selected['eclipse'])
                self.assertTrue(selected['remote_eclipse'])

    def test_docs_skip_product_but_run_site_and_overrides_certify_all(self):
        selected = self.select(['README.md', 'docs/assets/screenshot.png'])
        self.assertTrue(selected['site']);self.assertFalse(selected['code'])
        event = {'pull_request': {'base': {'sha': 'abc'}, 'labels': [{'name':'ci:full'}]}}
        for paths in (['README.md'], ['server/app/pom.xml']):
            selected = self.select(paths, event)
            for key in ('full', 'eclipse', 'remote_eclipse'):self.assertTrue(selected[key], key)
        self.assertFalse(self.select(['server/web/src/style.css'], {'before':'abc'}, 'push', 'refs/heads/main')['full'])
        self.assertFalse(self.select(['server/web/src/style.css'], {'before':'abc'}, 'push', 'refs/heads/main')['containers'])
        for name, ref in [('schedule','refs/heads/main'), ('workflow_dispatch','refs/heads/main'), ('push','refs/tags/v2')]:
            with patch.object(ci.subprocess,'run') as git:
                selected = ci.select_jobs({},name,ref,'def')
                for key in ('full', 'eclipse', 'remote_eclipse'):self.assertTrue(selected[key], key)
                git.assert_not_called()

    def test_selected_suites_always_have_their_required_fixture_and_tests(self):
        for path in ('README.md', 'server/web/src/style.css', 'server/web/src/today.js',
                     'server/web/src/markdown-field.js', 'server/app/src/main/java/net/ProjectResource.java',
                     'server/app/src/main/java/net/AuthenticationFilter.java', '.github/workflows/build.yml'):
            selected = self.select([path])
            with self.subTest(path=path):
                if selected['web']:self.assertTrue(selected['server'])
                if selected['containers']:self.assertTrue(selected['server_tests'])
                if selected['eclipse']:self.assertTrue(selected['server_tests'])
                if selected['remote_eclipse']:self.assertTrue(selected['server_tests'])
                if selected['server_tests']:self.assertTrue(selected['api'])

    def test_failed_history_certifies_all_and_empty_diff_skips_product_jobs(self):
        for status in (0, 128):
            with patch.object(ci.subprocess, 'run', return_value=subprocess.CompletedProcess([], status, b'', b'')):
                selected = ci.select_jobs({'before': 'abc'}, 'push', 'refs/heads/main', 'def')
                for key in ('full', 'eclipse', 'remote_eclipse'):
                    self.assertEqual(status != 0, selected[key], key)

    def test_main_web_merge_does_not_repeat_platform_or_database_certification(self):
        paths=['server/web/editor/structured-commands.js','server/web/src/markdown-field.js',
               'server/web/src/assets/milkdown/milkdown.js','server/web/src/locales/en.json',
               'server/web/tests/editor-experience.spec.js','docs/operations/MARKDOWN-EDITOR.md']
        selected=self.select(paths,{'before':'abc'},'push','refs/heads/main')
        for key in ('code','server','web','web_full'):self.assertTrue(selected[key],key)
        for key in ('full','server_tests','api','eclipse','remote_eclipse','containers','container_full'):self.assertFalse(selected[key],key)
        self.assertEqual(4,len(selected['browser_matrix']['include']))
        for path in ('server/app/src/main/java/net/ProjectResource.java','server/deploy/compose.yaml',
                     'server/app/src/main/java/net/DatabaseStore.java'):
            self.assertTrue(self.select([path],{'before':'abc'},'push','refs/heads/main')['container_full'])

    def test_every_main_change_produces_a_synology_distribution_without_forcing_certification(self):
        for paths in (['README.md'], ['.codex/hooks.json'], ['server/web/src/style.css'],
                      ['server/app/src/main/java/net/ProjectResource.java']):
            with self.subTest(paths=paths):
                selected = self.select(paths, {'before': 'abc'}, 'push', 'refs/heads/main')
                self.assertTrue(selected['synology_distribution'])
                self.assertFalse(selected['full'])
        self.assertFalse(self.select(['README.md'])['synology_distribution'])

    def test_browser_matrix_has_one_job_per_bounded_share(self):
        for size,expected in ((1,1),(6,1),(7,2),(19,4),(80,4)):
            rows=ci.browser_matrix(['fixture']*size)['include']
            self.assertEqual(list(range(1,expected+1)),[row['shard'] for row in rows])
            self.assertEqual({expected},{row['shards'] for row in rows})

    def test_pr_compares_target_to_tested_merge_and_push_previous_head_without_renames(self):
        with patch.object(ci.subprocess,'run',return_value=subprocess.CompletedProcess([],0,b'README.md\0',b'')) as git:
            ci.select_jobs({'pull_request':{'base':{'sha':'abc'}}},'pull_request','refs/pull/1/merge','synthetic-merge')
            self.assertEqual('abc..synthetic-merge',git.call_args.args[0][-1]);self.assertIn('--no-renames',git.call_args.args[0])
            ci.select_jobs({'before':'abc'},'push','refs/heads/main','def')
            self.assertEqual('abc..def',git.call_args.args[0][-1])

    def test_real_code_move_to_docs_still_validates(self):
        original=Path.cwd()
        with tempfile.TemporaryDirectory() as directory:
            try:
                os.chdir(directory)
                def git(*args):return subprocess.check_output(['git',*args],text=True).strip()
                git('init','-q');git('config','user.name','CI fixture');git('config','user.email','fixture@example.invalid')
                Path('Example.java').write_text('class Example {}');git('add','.');git('commit','-qm','Baseline');base=git('rev-parse','HEAD')
                Path('docs').mkdir();Path('Example.java').rename('docs/Example.java');git('add','.');git('commit','-qm','Move code')
                head = git('rev-parse', 'HEAD')
                event = {'pull_request': {'base': {'sha': base}}}
                self.assertTrue(ci.select_jobs(event, 'pull_request', 'refs/pull/1/merge', head)['full'])
            finally:os.chdir(original)

    def test_browser_arguments_are_bounded_and_unknown_specs_fail(self):
        self.assertEqual('--spec',browser.command(['today.spec.js'])[-2])
        self.assertNotIn('--spec',browser.command([]))
        for spec in ['../today.spec.js','missing.spec.js','--help',123]:
            with self.assertRaises(ValueError):browser.command([spec])
        self.assertEqual(['--shard','2/4'],browser.command(['today.spec.js'],'2/4')[-2:])
        for shard in ('0/4','5/4','4/2','1/0','1/4 --help',123):
            with self.assertRaises(ValueError):browser.command([],shard)

    def test_aggregate_rejects_skipped_selected_jobs_and_failed_selector(self):
        needs={'Changes':{'result':'success','outputs':{**{key:'false' for key in ('server','web','api','eclipse','remote_eclipse','containers','site')},'server':'true'}},
               'Server':{'result':'success'},'Web':{'result':'skipped'},'Publication-tooling':{'result':'success'}, 'Agent-quality':{'result':'success'}}
        self.assertEqual([],result.failures(needs))
        for state in ('skipped','failure','cancelled'):
            needs['Agent-quality']['result']=state
            self.assertEqual(['Agent-quality'],result.failures(needs))
        needs['Agent-quality']['result']='success'
        for state in ('skipped','failure','cancelled'):
            needs['Server']['result']=state;self.assertEqual(['Server'],result.failures(needs))
        needs['Changes']['result']='failure';self.assertEqual(['Changes'],result.failures(needs))
        needs['Changes']['result']='success';needs['Server']['result']='success'
        needs['Changes']['outputs']['containers']='true';needs['Containers']={'result':'failure'}
        self.assertEqual(['Containers'],result.failures(needs))
        del needs['Containers'];self.assertEqual(['Containers'],result.failures(needs))
        del needs['Changes']['outputs']['containers'];self.assertEqual(['Invalid validation selection'],result.failures(needs))

    def test_server_gate_requires_installed_client_but_accepts_unselected_desktop_build(self):
        outputs={key:'false' for key in ('server','web','api','eclipse','remote_eclipse','containers','site')}
        outputs['remote_eclipse']='true'
        needs={'Changes':{'result':'success','outputs':outputs},
               'Remote-Eclipse':{'result':'success'},'Build':{'result':'skipped'},
               'Publication-tooling':{'result':'success'}, 'Agent-quality':{'result':'success'}}
        self.assertEqual([],result.failures(needs))
        for state in ('skipped','failure','cancelled'):
            needs['Remote-Eclipse']['result']=state
            self.assertEqual(['Remote-Eclipse'],result.failures(needs))
        needs['Remote-Eclipse']['result']='success'
        del needs['Remote-Eclipse'];self.assertEqual(['Remote-Eclipse'],result.failures(needs))
        del outputs['remote_eclipse'];self.assertEqual(['Invalid validation selection'],result.failures(needs))
