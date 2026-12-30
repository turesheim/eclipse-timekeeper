#!/usr/bin/env python3
"""Select checks for PRs and main; uncertain history and sensitive changes fail open."""
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess


def documentation(path):
    return PurePosixPath(path).suffix.lower() == '.md' or path.startswith('docs/')


def agent_tooling(path):
    """Agent workflows have their own always-on validation job."""
    return path.startswith((".agents/", ".codex/", "evals/agent/")) or path in {
        "AGENTS.md", "skills-lock.json", "scripts/quality.py", "scripts/agent_hooks.py",
        "scripts/check_dev_environment.py", "scripts/tests/test_check_dev_environment.py",
        "scripts/remote_preflight.sh", "scripts/setup_linux_builder.sh",
        "scripts/tests/test_quality.py", "scripts/tests/test_agent_hooks.py",
    }


def test_tooling(path):
    # Publication-tooling always runs both sets of tests. The disposable
    # reMarkable probes run against a package and never ship in it.
    return (path in {"scripts/ci_changes.py", "scripts/tests/test_ci_changes.py",
                     "scripts/tests/test_remarkable_cloud_rig.py"}
            or path.startswith("scripts/remarkable/") and path.endswith((".py", ".mjs", ".java", ".sh")))


def product_paths(paths):
    return [p for p in paths
            if not test_tooling(p) and not documentation(p) and not agent_tooling(p)]


def validation_jobs(paths):
    product = product_paths(paths)
    return {"code": bool(product), "eclipse": any(desktop_path(p) for p in product)}


# Only the notebook codec has this test scope. Keep transport, credentials,
# storage, worker coordination and new classes on the ordinary reactor.
NOTEBOOK_CODEC = {
    f'server/app/src/{source}/java/net/resheim/timekeeper/server/Remarkable{name}.java'
    for source, names in (
        ('main', ('Diagram', 'Illustrations', 'Markup', 'NewNotebook', 'Notebook', 'Preview',
                  'Scene', 'Source', 'Styles', 'Text', 'TextEdit', 'Typeset')),
        ('test', ('IllustrationsTest', 'MarkupTest', 'NotebookTest', 'SourceTest', 'TextOrderTest')),
    )
    for name in names
}


def notebook_only(product):
    return bool(product) and NOTEBOOK_CODEC.issuperset(product)


def changed_paths(event, event_name, ref, head):
    if event_name not in ('push', 'pull_request') or ref.startswith('refs/tags/'):
        return None
    if event_name == 'pull_request':
        base = event.get("pull_request", {}).get("base", {}).get("sha")
        if not base:
            return None
        # The workflow tests GitHub's merge commit. Compare its tree to the
        # target tip to exclude changes already landed by squash or cherry-pick.
        comparison = f"{base}..{head}"
    else:
        base = event.get('before', '')
        if not base or set(base) == {'0'}:
            return None
        comparison = f'{base}..{head}'
    # Include the old path when code is deleted or moved into documentation.
    result = subprocess.run(['git', 'diff', '--no-renames', '--name-only', '-z', comparison],
                            capture_output=True, check=False)
    if result.returncode:
        return None
    return [os.fsdecode(path) for path in result.stdout.split(b'\0') if path]


LAYOUT_SPECS = ['design.spec.js', 'themes.spec.js', 'today.spec.js', 'mobile-navigation.spec.js']
FEATURE_SPECS = {
    'app.js': ['startup.spec.js', 'accounts.spec.js', 'workflow.spec.js', 'synchronization.spec.js', 'focus.spec.js'],
    'planned-tasks.js': ['planned-tasks.spec.js', 'today.spec.js', 'recent-notes.spec.js'],
    'recent-notes.js': ['recent-notes.spec.js', 'note-clients.spec.js'],
    'tasks.js': ['tasks.spec.js', 'task-improvements.spec.js', 'planned-tasks.spec.js', 'client-retirement.spec.js'],
    'tasks-model.js': ['tasks.spec.js', 'planned-tasks.spec.js', 'task-improvements.spec.js'],
    'sidebar-actions.js': ['sidebar-actions.spec.js', 'today-layout.spec.js', 'notes.spec.js'],
    'sidebar-resize.js': ['sidebar-actions.spec.js', 'today-layout.spec.js', 'notes.spec.js'],
    'focus-model.js': ['focus.spec.js', 'note-clients.spec.js', 'planned-tasks.spec.js'],
    'today.js': ['today.spec.js', 'day-notes.spec.js'],
    'calendar.js': ['calendar.spec.js', 'period-swipe.spec.js', 'session-editor.spec.js'],
    'focus.js': ['focus.spec.js'],
    'notes.js': ['notes.spec.js', 'day-notes.spec.js', 'notes-navigator.spec.js', 'recent-notes.spec.js'],
    'notes-folder-import.js': ['notes.spec.js'],
    'notes-account.js': ['notes-account.spec.js', 'notes.spec.js'],
    'calendar-subscriptions.js': ['calendar-subscriptions.spec.js'],
}


# Endpoint families and their tests share the same browser coverage.
# Unmapped Java (including shared request routing) retains all ordinary specs.
ENDPOINT_SPECS = {
    'Calendar': ['calendar.spec.js', 'calendar-subscriptions.spec.js', 'today.spec.js'],
    'DayNote': ['day-notes.spec.js', 'today.spec.js', 'today-synchronization.spec.js'],
    'WeekNote': ['today.spec.js', 'day-notes.spec.js'],
    'DayLabel': ['day-labels.spec.js', 'today-calendar.spec.js'],
    'NotesSearch': ['notes.spec.js', 'notes-navigator.spec.js', 'note-clients.spec.js'],
    'NoteTask': ['note-tasks.spec.js', 'note-task-controls.spec.js', 'planned-tasks.spec.js'],
    'TaskProvider': ['task-providers.spec.js', 'tasks.spec.js'],
    'RecentNotes': ['recent-notes.spec.js', 'note-clients.spec.js'],
    'Remarkable': ['remarkable.spec.js'],
    'WeatherLocations': ['weather-location.spec.js'],
}


def browser_specs(paths):
    specs = set()
    for path in paths:
        name = PurePosixPath(path).name
        if path.startswith('server/web/src/') and path.endswith('.css'):
            specs.update(LAYOUT_SPECS)
            if name == 'markdown.css':
                specs.update(['markdown-editor.spec.js', 'day-notes.spec.js', 'notes.spec.js'])
            if name == 'tasks.css':
                specs.update(['tasks.spec.js', 'planned-tasks.spec.js'])
            if name == 'notes.css':
                specs.update(['notes.spec.js', 'recent-notes.spec.js'])
        elif path == 'server/web/src/' + name and name in FEATURE_SPECS:
            specs.update(FEATURE_SPECS[name])
        elif path.startswith('server/app/src/') and name.endswith('.java'):
            family = next((key for key in ENDPOINT_SPECS if name.startswith(key)), None)
            if not family:
                return []
            specs.update(ENDPOINT_SPECS[family])
        elif path.startswith('server/web/tests/') and name.endswith('.spec.js'):
            specs.add(name)
        elif path == 'server/web/tests/performance-metrics.js':
            specs.add('performance.spec.js')
        else:
            return []  # Unknown/shared web behavior: run the complete browser suite.
    if any(path.startswith('server/web/src/') for path in paths):
        specs.add('performance.spec.js')
    root = Path(__file__).resolve().parents[1] / 'server/web/tests'
    return sorted(specs) if all((root / spec).is_file() for spec in specs) else []


def browser_matrix(specs):
    count = len(specs) if specs else len(list((Path(__file__).resolve().parents[1] / 'server/web/tests').glob('*.spec.js')))
    shards = max(1, min(4, (count + 5) // 6))
    return {'include': [{'shard': index, 'shards': shards} for index in range(1, shards + 1)]}


def sensitive_path(path):
    if path == 'server/web/src/app.js':
        return False
    if path.startswith('server/web/'):
        return path.endswith(('package.json', 'package-lock.json')) or PurePosixPath(path).name in {
            'api.js', 'credentials.js', 'webauthn.js', 'app.js', 'auth.js', 'passkeys.js',
            'account-password.js', 'bootstrap-session.js', 'task-provider-authorization.js'}
    if path.startswith('server/app/src/'):
        return not path.endswith('.java') or bool(re.search(
            r'(Auth|Token|Credential|Passkey|Recovery|Backup|Restore|Archive|Schema|Migration|Database|Store|Repository|Sql|Vault)',
            path, re.I))
    return True


def contract_path(path):
    return (path in {'common/api/openapi.json', 'common/api/tests/requirements.txt'}
            or path.startswith('common/api/tests/') and path.endswith('.py'))


def desktop_path(path):
    # Server and CI/deployment tooling do not compile into the Eclipse client.
    # Shared code, root build inputs and unknown product paths still select all
    # desktop platforms. Release/nightly/manual/full overrides do so separately.
    # The OpenAPI contract and its Python validators run outside Tycho.
    # Keep API validation and the Linux installed-client checks for both.
    return not contract_path(path) and not path.startswith(('server/', 'scripts/', '.github/'))


def select_jobs(event, event_name, ref, head):
    paths = changed_paths(event, event_name, ref, head)
    override = any(label.get('name') == 'ci:full' for label in event.get('pull_request', {}).get('labels', []))
    return jobs_for_paths(paths, event_name, ref, override)


def jobs_for_paths(paths, event_name='pull_request', ref='', override=False):
    product = product_paths(paths or [])
    sensitive = any(sensitive_path(p) for p in product)
    # Nightly/manual/tag runs certify everything. Main keeps the complete
    # server reactor for backend changes, including notebook-only merges.
    certify_all = paths is None or override
    full = certify_all or bool(sensitive)
    code = full or bool(product)
    backend = any(not p.startswith('server/web/') for p in product)
    specs = [] if full else browser_specs(product)
    # The published API and its validators need client interoperability, but
    # cannot change the container image's database or installer behavior alone.
    contract_only = bool(product) and all(contract_path(p) for p in product)
    deployment = full and (certify_all or not contract_only)
    return {
        'code': code,
        'synology_distribution': code or ref == 'refs/heads/main',
        'full': full,
        'eclipse': certify_all or any(desktop_path(p) for p in product),
        'remote_eclipse': full,
        'server': code,  # The exact packaged server supplies browser fixtures.
        'server_tests': full or backend,
        'remarkable_tests': event_name == 'pull_request' and not full and notebook_only(product),
        'api': full or backend,
        'web': code,
        'web_full': code and not specs,
        'containers': deployment and event_name != 'push',
        'container_full': full or backend,
        'site': deployment or any(documentation(p) and not agent_tooling(p) for p in (paths or [])),
        'browser_specs': specs,
        'browser_matrix': browser_matrix(specs),
    }


def requires_build(event, event_name, ref, head):
    return select_jobs(event, event_name, ref, head)['code']


if __name__ == '__main__':
    event = json.loads(Path(os.environ['GITHUB_EVENT_PATH']).read_text())
    jobs = select_jobs(event, os.environ['GITHUB_EVENT_NAME'], os.environ['GITHUB_REF'], os.environ['GITHUB_SHA'])
    with open(os.environ['GITHUB_OUTPUT'], 'a') as output:
        for name, value in jobs.items():
            output.write(f'{name}={json.dumps(value, separators=(",", ":"))}\n')
    report = json.dumps(jobs, indent=2)
    print(report)
    if os.environ.get('GITHUB_STEP_SUMMARY'):
        with open(os.environ['GITHUB_STEP_SUMMARY'], 'a') as summary:
            summary.write('## Selected validation\n```json\n' + report + '\n```\n')
