/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');

// Exercise the deployed inline script, rather than maintaining a test copy.
const workflow = readFileSync(join(__dirname, 'codeant_notice.yml'), 'utf8');
const script = workflow.split('          script: |\n')[1]
  .split('\n').map(line => line.replace(/^            /, '')).join('\n');
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const execute = new AsyncFunction('github', 'context', 'core', script);
const marker = '<!-- flink-agents-codeant-evaluation-notice -->';

function fixture({ linked = false, comments = [], state = 'open' } = {}) {
  const pr = {
    number: 1560, state,
    head: { ref: 'topic', repo: { full_name: 'contributor/flink-agents' } },
    base: { ref: 'main', repo: { full_name: 'apache/flink-agents' } },
  };
  const context = {
    repo: { owner: 'apache', repo: 'flink-agents' },
    payload: { workflow_run: {
      head_repository: { full_name: pr.head.repo.full_name, owner: { login: 'contributor' } },
      head_branch: 'topic', pull_requests: linked ? [{ number: 1560 }] : [],
    } },
  };
  const created = [];
  const candidates = [pr];
  const github = {
    rest: {
      pulls: { list() {}, get: async args => {
        assert.equal(args.pull_number, 1560);
        return { data: pr };
      } },
      issues: { listComments() {}, createComment: async args => created.push(args) },
    },
    paginate: async (method, args) => {
      assert.equal(args.per_page, 100);
      if (method === github.rest.pulls.list) {
        assert.equal(args.head, 'contributor:topic');
        assert.equal(args.state, 'open');
        return candidates;
      }
      assert.equal(method, github.rest.issues.listComments);
      return comments;
    },
  };
  return { pr, candidates, created, github, context,
    run: () => execute(github, context, { info() {} }) };
}

for (const linked of [true, false]) {
  test(linked ? 'linked PR' : 'fork PR fallback', async () => {
    const f = fixture({ linked });
    await f.run();
    assert.equal(f.created.length, 1);
    assert.equal(f.created[0].issue_number, 1560);
    assert.ok(f.created[0].body.includes(marker));
    assert.ok(f.created[0].body.includes('not required to address them'));
  });
}
test('rerun finds a bot marker after unrelated comments', async () => {
  const comments = Array.from({ length: 100 }, () => ({ body: 'other' }));
  comments.push({ user: { login: 'github-actions[bot]' }, body: marker });
  const f = fixture({ comments });
  await f.run();
  assert.equal(f.created.length, 0);
});
test('a contributor marker does not suppress the notice', async () => {
  const f = fixture({ comments: [{ user: { login: 'contributor' }, body: marker }] });
  await f.run();
  assert.equal(f.created.length, 1);
});
test('closed PR is skipped', async () => {
  const f = fixture({ linked: true, state: 'closed' });
  await f.run();
  assert.equal(f.created.length, 0);
});
test('no fork match is skipped', async () => {
  const f = fixture();
  f.candidates.length = 0;
  await f.run();
  assert.equal(f.created.length, 0);
});
test('ambiguous fork matches fail without posting', async () => {
  const f = fixture();
  f.candidates.push({ ...f.pr, number: 1561 });
  await assert.rejects(f.run(), /Multiple matching PRs/);
  assert.equal(f.created.length, 0);
});
test('a linked PR from another head repository is rejected', async () => {
  const f = fixture({ linked: true });
  f.pr.head.repo.full_name = 'other/flink-agents';
  await assert.rejects(f.run(), /does not match/);
  assert.equal(f.created.length, 0);
});
test('API list failure does not post', async () => {
  const f = fixture({ linked: true });
  f.github.paginate = async () => { throw new Error('API unavailable'); };
  await assert.rejects(f.run(), /API unavailable/);
  assert.equal(f.created.length, 0);
});
test('workflow uses the open-trigger chain without PR code execution', () => {
  assert.match(workflow, /workflows: \[PR-Open-Trigger\]/);
  assert.match(workflow, /types: \[requested\]/);
  assert.match(workflow, /workflow_run.event == 'pull_request'/);
  assert.doesNotMatch(workflow, /pull_request_target|actions\/checkout|\bsecrets\./);
  assert.match(workflow, /permissions:\n  pull-requests: write\n/);
});
