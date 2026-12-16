        let commits = [];
        let selectedCommits = new Set();
        let commitMode = 'select';
        // 'source': the Builder builds commits (commitMode picks how they are given);
        // 'official': a published build of the build store is tested as is.
        let buildSource = 'source';
        const DEFAULT_OFFICIAL_SERIES = '11.5';
        let officialBuilds = [];          // [{version, series, commit, build, lastModified}], newest first
        let officialSeries = [];          // release lines in the store, newest first
        let officialSeriesSelected = null;
        let officialStoreUrl = '';
        let officialBuildsState = 'idle'; // idle | loading | loaded | error
        const selectedOfficialBuilds = new Set();
        // The testcases branch follows the selected official builds until the user edits it
        let tcBranchTouched = false;
        let tcBranchSuggested = false;
        let officialDefaultApplied = false;
        let workers = [];  // Initialize empty, will be populated on load
        let currentPage = 1;
        let isLoadingCommits = false;
        let builderCommitBuildMode = null;
        let baselineModeTouched = false;
        const DEFAULT_CUBRID_BRANCH = (window.SERVER_CONFIG && window.SERVER_CONFIG.githubDefaultBranch)
            ? window.SERVER_CONFIG.githubDefaultBranch
            : 'develop';
        // Custom Script attachments (client-side buffer)
        let customScriptAttachments = []; // { name, size, targetPath, contentBase64 }
        let customScriptAttachmentsLoading = 0;

        // Testcase repository per test type. Shell and SQL cases live in different
        // repos, so the "Test Cases Branch" field means a different branch for each
        // and the builder takes it under a different payload key.
        const DEFAULT_TEST_TYPE = 'shell';
        const DEFAULT_TC_BRANCH = 'develop';
        const TC_REPOS = {
            shell: {
                repo: 'cubrid-testcases-private-ex',
                url: 'https://github.com/CUBRID/cubrid-testcases-private-ex',
                payloadKey: 'shellTcBranch'
            },
            sql: {
                repo: 'cubrid-testcases',
                url: 'https://github.com/CUBRID/cubrid-testcases',
                payloadKey: 'sqlTcBranch'
            }
        };
        // One remembered branch per test type: a branch of the shell repo usually does
        // not exist in the SQL repo, so switching test type must not carry it over.
        const tcBranchByTestType = { shell: DEFAULT_TC_BRANCH, sql: DEFAULT_TC_BRANCH };
        let tcBranchInputTestType = DEFAULT_TEST_TYPE; // test type whose branch the input currently holds

        function onBuildModeRadioChange(event) {
            const target = event && event.target;
            if (!target || target.name !== 'buildMode') return;
            baselineModeTouched = true;
            updateBaselineDisplay();
        }

        // VM testers configured on the Builder (vm_tester_nodes), and its QAHome consumer queue
        // (consumerQueue: {enabled, queue, maxParallel}), from /api/builder/health
        let vmTesterNodes = [];
        let consumerQueue = null;
        // VM testers a VM-mode request runs on: the Builder's vm_tester_nodes until the user
        // adds or removes one
        let vmTesters = [];
        let vmTestersTouched = false;
        // Configured VM testers left out of the default list because they did not answer
        let vmTestersDown = [];

        // A VM tester counts as reachable when its /health answers healthy in vm mode
        async function isReachableVmTester(address) {
            try {
                const response = await fetch(`/api/tester/health?ip=${encodeURIComponent(address)}`);
                if (!response.ok) return false;
                const data = await response.json();
                return !data.error && data.status === 'healthy' && data.executionMode === 'vm';
            } catch (e) {
                return false;
            }
        }

        // Default VM tester list: the Builder's vm_tester_nodes that are up, in their configured order
        async function loadDefaultVmTesters(nodes) {
            const up = await Promise.all(nodes.map(isReachableVmTester));
            if (vmTestersTouched) return; // the user edited the list meanwhile
            vmTesters = nodes.filter((_, i) => up[i]);
            vmTestersDown = nodes.filter((_, i) => !up[i]);
            renderVmTesters();
            updateExecutionModeState();
        }

        function getSelectedExecutionMode() {
            const checked = document.querySelector('input[name="executionMode"]:checked');
            return checked ? checked.value : 'docker';
        }

        // VM and consumer execution run shell tests on VMs: unavailable for SQL, and the worker
        // list does not apply while either is selected. Consumer execution also needs the
        // Builder's consumer queue.
        function updateExecutionModeState() {
            const dockerRadio = document.getElementById('executionModeDocker');
            const vmRadio = document.getElementById('executionModeVm');
            const consumerRadio = document.getElementById('executionModeConsumer');
            const storage = document.getElementById('shellStorageSection');
            if (storage) storage.hidden = getSelectedExecutionMode() !== 'docker' || getSelectedTestType() !== 'shell';
            const note = document.getElementById('executionModeNote');
            if (!dockerRadio || !vmRadio) return;
            const sql = getSelectedTestType() === 'sql';
            const consumerEnabled = !!(consumerQueue && consumerQueue.enabled);
            vmRadio.disabled = false;
            if (consumerRadio) consumerRadio.disabled = !consumerEnabled;
            if ((vmRadio.checked && vmRadio.disabled) || (consumerRadio && consumerRadio.checked && consumerRadio.disabled)) {
                dockerRadio.checked = true;
            }
            const mode = getSelectedExecutionMode();
            const workerSection = document.getElementById('workerSection');
            if (workerSection) workerSection.style.display = mode === 'docker' ? '' : 'none';
            const vmTesterSection = document.getElementById('vmTesterSection');
            if (vmTesterSection) vmTesterSection.style.display = mode === 'vm' ? '' : 'none';
            if (note) {
                if (mode === 'vm') {
                    const down = vmTestersDown.length > 0 && !vmTestersTouched
                        ? ' Not reachable, so not added: ' + vmTestersDown.join(', ') + '.'
                        : '';
                    note.textContent = (vmTesters.length > 0
                        ? (sql ? 'SQL' : 'Shell') + ' cases run one at a time on each VM tester below, in parallel across them'
                            + (sql ? ', with the VM\'s own CTP SQL tool and SQL conf.' : '.')
                        : (vmTesterNodes.length > 0
                            ? 'Add at least one VM tester below.'
                            : 'Add at least one VM tester below (none are configured on the Builder in vm_tester_nodes).')) + down;
                } else if (mode === 'consumer') {
                    note.textContent = (sql ? 'SQL' : 'Shell') + ' cases run on idle QAHome regression VMs that take the request from '
                        + consumerQueue.queue + ', one case at a time per VM, on up to ' + consumerQueue.maxParallel
                        + ' VMs. Cases wait while the VMs run regression.';
                } else if (consumerRadio && !consumerEnabled) {
                    note.textContent = 'Cases run in Docker containers on the worker nodes. VM (regression): not configured on the Builder (consumer_activemq_url).';
                } else {
                    note.textContent = 'Cases run in Docker containers on the worker nodes.';
                }
            }
        }

        function onExecutionModeRadioChange(event) {
            const target = event && event.target;
            if (!target || target.name !== 'executionMode') return;
            updateExecutionModeState();
        }

        // Bind at parse-time (not inside DOMContentLoaded) so it still works even if some init code throws.
        // Capture phase makes it resilient across browsers and DOM structures.
        document.addEventListener('change', onBuildModeRadioChange, true);
        document.addEventListener('input', onBuildModeRadioChange, true);
        document.addEventListener('change', onExecutionModeRadioChange, true);

        // Initialize
        document.addEventListener('DOMContentLoaded', () => {
            // Get and set default worker IP
            fetch('/api/local-ip')
                .then(res => res.json())
                .then(data => {
                    if (data.ip) {
                        workers = [`${data.ip}`];
                        renderWorkers();
                    }
                })
                .catch(() => {
                    workers = ['localhost'];
                    renderWorkers();
                });
            
            loadCommits();
            setupEventListeners();
            loadRecentReports();
            
            // Check for active sessions on page load
            checkForActiveSessions();
            refreshBuildQueue();
            updateBaselineDisplay();
            refreshBuilderCommitMode();
            resetTestTypeToDefault();
            resetBuildSourceToDefault();
            applyBuildOnlyState();
        });

        // Browsers restore <select> and <input> values across reloads and back
        // navigation, so a page reload could silently resume the previous session's
        // SQL selection. Pin the test type (and its testcases branch) back to the
        // Shell default on every load.
        function resetTestTypeToDefault() {
            const select = document.getElementById('testTypeSelect');
            if (select) select.value = DEFAULT_TEST_TYPE;
            const tcBranchInput = document.getElementById('tcBranchInput');
            if (tcBranchInput) tcBranchInput.value = DEFAULT_TC_BRANCH;
            tcBranchByTestType.shell = DEFAULT_TC_BRANCH;
            tcBranchByTestType.sql = DEFAULT_TC_BRANCH;
            tcBranchInputTestType = DEFAULT_TEST_TYPE;
            applyCustomFieldsForTestType();
            // Docker is the default; a reload must not resume a previous VM selection
            const dockerRadio = document.getElementById('executionModeDocker');
            if (dockerRadio) dockerRadio.checked = true;
            updateExecutionModeState();
        }

        // As the test type: a reload starts from building commits, without the full SQL suite
        function resetBuildSourceToDefault() {
            const sourceRadio = document.getElementById('buildSourceSource');
            if (sourceRadio) sourceRadio.checked = true;
            const fullSuite = document.getElementById('sqlFullSuiteToggle');
            if (fullSuite) fullSuite.checked = false;
            tcBranchTouched = false;
            tcBranchSuggested = false;
            setBuildSource('source');
        }

        // Latest queue snapshot (load-first: refreshed on page load, manual refresh, and background polling)
        // The Builder runs up to max_concurrent_requests requests at once (running, oldest first);
        // the rest are queued.
        let lastQueueSnapshot = { running: [], queued: [] };
        const isRunningIn = (snap, id) => !!(snap && Array.isArray(snap.running) && id && snap.running.includes(id));
        const firstRunningIn = (snap) => (snap && Array.isArray(snap.running) && snap.running.length > 0) ? snap.running[0] : null;
        // Transient UI state: show the most recently finished request in the queue list until a user action clears it.
        let transientFinishedTaskId = null;
        let transientFinishedAtMs = 0;
        let queueAutoRefreshTimer = null;
        const requestMetaCache = new Map(); // taskId -> request.json payload (best-effort)

        function buildQueueSnapshot(activeTaskIds, queuedTaskIds) {
            const active = Array.isArray(activeTaskIds) ? activeTaskIds.filter(Boolean) : [];
            const queued = Array.isArray(queuedTaskIds) ? queuedTaskIds.filter(Boolean) : [];

            // Stable order: request IDs embed timestamps, so lexicographic sort matches chronology.
            const activeSorted = [...new Set(active)].sort();
            const queuedOrdered = queued; // LinkedBlockingQueue iteration is insertion-ordered

            return {
                running: activeSorted,
                queued: queuedOrdered
            };
        }

        async function refreshBuildQueue(currentId) {
            const summaryEl = document.getElementById('build-queue-summary');
            const itemsEl = document.getElementById('build-queue-items');
            if (!summaryEl || !itemsEl) return;

            try {
                const prevRunning = (lastQueueSnapshot && Array.isArray(lastQueueSnapshot.running)) ? lastQueueSnapshot.running : [];
                const resp = await fetch('/api/builder/status');
                if (!resp.ok) {
                    throw new Error(`Queue status unavailable: ${resp.status} ${resp.statusText}`);
                }
                const data = await resp.json();

                const activeIds = Array.isArray(data.activeTasks) ? data.activeTasks.map(t => t.taskId).filter(Boolean) : [];
                const queuedIds = Array.isArray(data.queuedTaskIds) ? data.queuedTaskIds : [];

                const newSnap = buildQueueSnapshot(activeIds, queuedIds);
                lastQueueSnapshot = newSnap;

                // Detect completion from queue transitions: a request that was running and is now
                // neither running nor queued has finished (several can run, so check each)
                for (const finishedId of prevRunning) {
                    if (isRunningIn(newSnap, finishedId)) continue;
                    const stillQueued = Array.isArray(newSnap.queued) && newSnap.queued.includes(finishedId);
                    if (stillQueued) continue;
                    transientFinishedTaskId = finishedId;
                    transientFinishedAtMs = Date.now();

                    // If the status monitor is currently viewing the finished task, refresh it once so it flips to Completed.
                    try {
                        const currentViewId = sessionStorage.getItem('viewTaskId') || sessionStorage.getItem('activeTaskId');
                        if (currentViewId && currentViewId === finishedId && typeof window.__pollStatus === 'function') {
                            window.__pollStatus(finishedId);
                        }
                    } catch (e) {
                        // ignore
                    }
                }

                // The monitored request, while it waits or runs: nothing else polled it, so a queued
                // request kept its first queue position and never showed that it had started.
                try {
                    const monitoredId = sessionStorage.getItem('viewTaskId') || sessionStorage.getItem('activeTaskId');
                    const waitingOrRunning = monitoredId && (isRunningIn(newSnap, monitoredId)
                        || (Array.isArray(newSnap.queued) && newSnap.queued.includes(monitoredId)));
                    if (waitingOrRunning && !prevRunning.includes(monitoredId) && typeof window.__pollStatus === 'function') {
                        window.__pollStatus(monitoredId);
                    }
                } catch (e) {
                    // ignore
                }

                const pinnedId = sessionStorage.getItem('activeTaskId');
                const viewingId = currentId || sessionStorage.getItem('viewTaskId') || pinnedId;

                const runningCount = Array.isArray(lastQueueSnapshot.running) ? lastQueueSnapshot.running.length : 0;
                const queuedCount = Array.isArray(lastQueueSnapshot.queued) ? lastQueueSnapshot.queued.length : 0;
                const busy = (runningCount + queuedCount) > 0;
                summaryEl.innerHTML = '<span class="pipeline-state ' + (busy ? 'busy' : 'idle') + '">' +
                    '<span class="live-dot"></span>' +
                    (busy ? runningCount + ' running, ' + queuedCount + ' queued' : 'Idle') +
                    '</span>';

                const items = [];
                const shouldShowFinished = !!transientFinishedTaskId &&
                    !isRunningIn(lastQueueSnapshot, transientFinishedTaskId) &&
                    !(Array.isArray(lastQueueSnapshot.queued) && lastQueueSnapshot.queued.includes(transientFinishedTaskId));

                if (runningCount === 0 && queuedCount === 0 && !shouldShowFinished) {
                    // The static placeholder inside #statusMonitor already says this
                    // when nothing is running; a second copy here just repeats it.
                    itemsEl.innerHTML = '';
                    return lastQueueSnapshot;
                }

                const renderItem = (id, state, subtitle) => {
                    const badges = [];
                    if (state === 'running') badges.push('<span class="queue-badge running">RUNNING</span>');
                    else if (state === 'finished') badges.push('<span class="queue-badge finished">FINISHED</span>');
                    else badges.push('<span class="queue-badge queued">QUEUED</span>');
                    
                    if (id && id === viewingId) badges.push('<span class="queue-badge viewing">VIEWING</span>');
                    if (id && pinnedId && id === pinnedId) badges.push('<span class="queue-badge pinned">PINNED</span>');
                    
                    const removeBtn = state === 'finished' ? '' : `
                        <button class="queue-remove" data-task-id="${id}" data-queue-state="${state}" title="Remove request">
                            ✕
                        </button>
                    `;
                    return `
                        <div class="queue-item" data-task-id="${id}" data-queue-state="${state}">
                            <div class="queue-left">
                                <div class="queue-id">${id}</div>
                                <div class="queue-subtitle">${subtitle}</div>
                            </div>
                            <div class="queue-right">
                                <div class="queue-badges">${badges.join('')}</div>
                                ${removeBtn}
                            </div>
                        </div>
                    `;
                };

                if (shouldShowFinished) {
                    items.push(renderItem(
                        transientFinishedTaskId,
                        'finished',
                        'Finished (temporary). Press Refresh Status or click another request to clear.'
                    ));
                }
                // Every running request, oldest first, each with its own cancel button
                lastQueueSnapshot.running.forEach(id => {
                    items.push(renderItem(id, 'running', runningCount > 1 ? 'Running on builder (with ' + (runningCount - 1) + ' other' + (runningCount > 2 ? 's' : '') + ')' : 'Currently running on builder'));
                });
                // True queued tasks (position based ONLY on queued list)
                if (Array.isArray(lastQueueSnapshot.queued)) {
                    lastQueueSnapshot.queued.forEach((id, idx) => {
                        items.push(renderItem(id, 'queued', `Queue position ${idx + 1}`));
                    });
                }

                itemsEl.innerHTML = items.join('');

                // Allow clicking queue items to switch the monitor view (if monitoring is active)
                itemsEl.querySelectorAll('.queue-item').forEach(el => {
                    el.addEventListener('click', async () => {
                        const id = el.getAttribute('data-task-id');
                        // Clear transient finished marker only when switching to a different request.
                        if (transientFinishedTaskId && id && id !== transientFinishedTaskId) {
                            transientFinishedTaskId = null;
                            transientFinishedAtMs = 0;
                        }
                        if (window.switchMonitorTask && id) {
                            await window.switchMonitorTask(id);
                            await refreshBuildQueue(id);
                        } else {
                            // If no monitor active yet, try to bootstrap one from request.json
                            try {
                                const resp = await fetch(`/api/log-root/${id}/request.json`);
                                let req = { taskId: id, requestId: id, commits: [], tests: [] };
                                if (resp.ok) {
                                    const text = await resp.text();
                                    req = JSON.parse(text);
                                    req.taskId = req.taskId || id;
                                    req.requestId = req.requestId || id;
                                    if (!Array.isArray(req.commits)) req.commits = [];
                                    if (!Array.isArray(req.tests)) req.tests = [];
                                }
                                startStatusMonitoring(req);
                                showToast('Monitoring build from queue. Press Refresh to cycle to the next build.', 'info');
                            } catch (e) {
                                showToast('Could not load request details for this queue item.', 'error');
                            }
                        }
                    });
                });

                // Allow removing queue items via ✕ button
                itemsEl.querySelectorAll('.queue-remove').forEach(btn => {
                    btn.addEventListener('click', async (event) => {
                        event.stopPropagation();
                        const taskId = btn.getAttribute('data-task-id');
                        const state = btn.getAttribute('data-queue-state');
                        if (!taskId) return;

                        const isRunning = state === 'running';
                        const confirmMsg = isRunning
                            ? `Cancel running request ${taskId}? This stops Docker containers and deletes request logs.`
                            : `Remove request ${taskId}? This will delete its request logs and clean up related artifacts.`;
                        if (!window.confirm(confirmMsg)) {
                            return;
                        }

                        btn.disabled = true;
                        try {
                            const resp = await fetch('/api/builder/queue/remove', {
                                method: 'POST',
                                headers: { 'Content-Type': 'application/json' },
                                body: JSON.stringify({ taskId })
                            });
                            const text = await resp.text();
                            let payload = {};
                            try {
                                payload = text ? JSON.parse(text) : {};
                            } catch (e) {
                                payload = {};
                            }

                            if (!resp.ok) {
                                const msg = payload.error || text || 'Request failed';
                                throw new Error(msg);
                            }

                            const status = payload.status || '';
                            if (status === 'cancel_requested') {
                                showToast(`Cancel requested for ${taskId}.`, 'info');
                            } else if (status === 'removed') {
                                showToast(`Removed ${taskId} from queue.`, 'success');
                            } else if (status === 'not_found') {
                                showToast(`Request ${taskId} not found.`, 'warning');
                            } else {
                                showToast(`Request ${taskId} updated.`, 'info');
                            }

                            const activeId = sessionStorage.getItem('activeTaskId');
                            const viewId = sessionStorage.getItem('viewTaskId');
                            if (taskId === activeId) sessionStorage.removeItem('activeTaskId');
                            if (taskId === viewId) sessionStorage.removeItem('viewTaskId');

                            if (window.refreshBuildStatus) {
                                await window.refreshBuildStatus();
                            }
                            await refreshBuildQueue(sessionStorage.getItem('viewTaskId') || sessionStorage.getItem('activeTaskId'));
                        } catch (e) {
                            showToast(`Failed to remove request: ${e.message}`, 'error');
                        } finally {
                            btn.disabled = false;
                        }
                    });
                });

                // Background auto-refresh while something is running (low frequency to limit load)
                if (queueAutoRefreshTimer) {
                    clearTimeout(queueAutoRefreshTimer);
                    queueAutoRefreshTimer = null;
                }
                const hasActivity = runningCount > 0;
                if (hasActivity) {
                    queueAutoRefreshTimer = setTimeout(() => {
                        refreshBuildQueue(sessionStorage.getItem('viewTaskId') || sessionStorage.getItem('activeTaskId'));
                    }, 10000);
                }

                return lastQueueSnapshot;
            } catch (e) {
                summaryEl.textContent = 'Build queue unavailable';
                itemsEl.innerHTML = `<div style="color: var(--error);">${escapeHtml(e && e.message ? e.message : String(e))}</div>`;
                return lastQueueSnapshot;
            }
        }

        // Setup event listeners
        function setupEventListeners() {
            // Enter key to add worker
            document.getElementById('newWorkerInput').addEventListener('keypress', (e) => {
                if (e.key === 'Enter') {
                    addWorker();
                }
            });

            // Auto-validate callback URL
            document.getElementById('callbackUrl').addEventListener('blur', validateCallbackUrl);
            
            // Update commit count when manual input changes
            document.getElementById('manualCommitInput').addEventListener('input', updateCommitCount);
            // PR input updates count if present
            const prInput = document.getElementById('prNumberInput');
            if (prInput) prInput.addEventListener('input', updateCommitCount);

            // Custom Script attachments
            const attachInput = document.getElementById('customScriptAttachments');
            if (attachInput) {
                attachInput.addEventListener('change', onCustomScriptAttachmentsSelected);
            }

            const buildOnlyToggle = document.getElementById('buildOnlyToggle');
            if (buildOnlyToggle) {
                buildOnlyToggle.addEventListener('change', () => {
                    applyBuildOnlyState();
                });
            }

            document.querySelectorAll('input[name="buildSource"]').forEach(radio => {
                radio.addEventListener('change', () => {
                    if (radio.checked) setBuildSource(radio.value);
                });
            });
            const officialFilter = document.getElementById('officialBuildFilter');
            if (officialFilter) {
                officialFilter.addEventListener('input', renderOfficialList);
            }
            const fullSuiteToggle = document.getElementById('sqlFullSuiteToggle');
            if (fullSuiteToggle) {
                fullSuiteToggle.addEventListener('change', () => {
                    applyTestCasesDisabledState();
                    applyTcBranchSectionState();
                });
            }
            const tcBranchInput = document.getElementById('tcBranchInput');
            if (tcBranchInput) {
                tcBranchInput.addEventListener('input', () => {
                    tcBranchTouched = true;
                    tcBranchSuggested = false;
                    updateTcBranchHint();
                    updateSqlFullSuiteNote();
                });
            }

            const reuseArtifactsToggle = document.getElementById('reuseArtifactsToggle');
            if (reuseArtifactsToggle) {
                reuseArtifactsToggle.addEventListener('change', () => {
                    const warning = document.getElementById('reuseArtifactsWarning');
                    if (warning) {
                        warning.style.display = reuseArtifactsToggle.checked ? 'block' : 'none';
                    }
                });
            }
        }

        function validateGitRefName(branch) {
            const v = (branch || '').trim();
            if (!v) return null; // blank means "use default"
            if (v === '@') return 'Branch name cannot be "@"';
            if (v.startsWith('-')) return 'Branch name cannot start with "-"';
            if (v.startsWith('/') || v.endsWith('/')) return 'Branch name cannot start or end with "/"';
            if (v.startsWith('.') || v.endsWith('.')) return 'Branch name cannot start or end with "."';
            if (v.endsWith('.lock')) return 'Branch name cannot end with ".lock"';
            if (v.includes('..')) return 'Branch name cannot contain ".."';
            if (v.includes('//')) return 'Branch name cannot contain "//"';
            if (v.includes('@{')) return 'Branch name cannot contain "@{"';
            if (/[\x00-\x20~^:?*[\]\\]/.test(v)) return 'Branch name contains unsupported characters';
            return null;
        }

        function getValidatedGitRefInput(inputId, defaultValue, label, options = {}) {
            const { syncInput = false } = options;
            const input = document.getElementById(inputId);
            const raw = input ? input.value : '';
            const branch = (raw || '').trim() || defaultValue;
            const validationError = validateGitRefName(branch);
            if (validationError) {
                throw new Error(`Invalid ${label} '${branch}': ${validationError}`);
            }
            if (syncInput && input) {
                input.value = branch;
            }
            return branch;
        }

        function getSelectedCubridBranch(options = {}) {
            return getValidatedGitRefInput('cubridBranchInput', DEFAULT_CUBRID_BRANCH, 'CUBRID branch', options);
        }

        function getSelectedTcBranch(options = {}) {
            return getValidatedGitRefInput('tcBranchInput', DEFAULT_TC_BRANCH, 'testcases branch', options);
        }

        function getSelectedTestType() {
            const select = document.getElementById('testTypeSelect');
            return (select && select.value === 'sql') ? 'sql' : DEFAULT_TEST_TYPE;
        }

        // Test type selector changed (called from HTML onchange)
        function onTestTypeChange() {
            applyTestCasesDisabledState();
            applyTcBranchSectionState();
            applyCustomFieldsForTestType();
            updateExecutionModeState();
        }

        // In Custom Script mode, show shell vs SQL custom fields per selected test type.
        function applyCustomFieldsForTestType() {
            const shellFields = document.getElementById('customShellFields');
            const sqlFields = document.getElementById('customSqlFields');
            if (!shellFields || !sqlFields) return;
            const isSql = getSelectedTestType() === 'sql';
            shellFields.style.display = isSql ? 'none' : 'block';
            sqlFields.style.display = isSql ? 'block' : 'none';
        }

        function setSectionDisabled(section, disabled) {
            if (!section) return;
            section.classList.toggle('section-disabled', !!disabled);
        }

        function isBuildOnlyEnabled() {
            const toggle = document.getElementById('buildOnlyToggle');
            return !!(toggle && toggle.checked);
        }

        function isOfficialSource() {
            return buildSource === 'official';
        }

        // Custom Script is a way of building from source; an official build has no commit to give
        function isCustomMode() {
            return !isOfficialSource() && commitMode === 'custom';
        }

        function isBuildOnlyAvailable() {
            // An official build is already built
            return !isOfficialSource() && commitMode !== 'custom';
        }

        // Every SQL case of the testcases branch instead of a list (SQL, not custom, not build-only)
        function isSqlFullSuiteAvailable() {
            return getSelectedTestType() === 'sql' && !isCustomMode() && !isBuildOnlyActive();
        }

        function isSqlFullSuiteActive() {
            const toggle = document.getElementById('sqlFullSuiteToggle');
            return !!(toggle && toggle.checked) && isSqlFullSuiteAvailable();
        }

        function isBuildOnlyActive() {
            return isBuildOnlyAvailable() && isBuildOnlyEnabled();
        }

        function applyTestCasesDisabledState() {
            const testsInput = document.getElementById('testsInput');
            const testsInputLabel = document.getElementById('testsInputLabel');
            if (!testsInput) return;

            const buildOnly = isBuildOnlyActive();
            const customMode = isCustomMode();
            const fullSuite = isSqlFullSuiteActive();
            const disabled = buildOnly || customMode || fullSuite;

            testsInput.disabled = disabled;
            testsInput.style.opacity = disabled ? '0.5' : '1';
            testsInput.style.cursor = disabled ? 'not-allowed' : 'text';

            const fullSuiteRow = document.getElementById('sqlFullSuiteRow');
            if (fullSuiteRow) {
                fullSuiteRow.style.display = isSqlFullSuiteAvailable() ? 'flex' : 'none';
            }
            updateSqlFullSuiteNote();

            if (customMode) {
                testsInput.placeholder = 'Test cases are configured in Custom Script section above';
                testsInput.value = '';
            } else if (fullSuite) {
                testsInput.placeholder = 'The full SQL suite runs every sql/**/cases/*.sql of the testcases branch';
            } else if (buildOnly) {
                testsInput.placeholder = 'Build-only mode skips tests';
            } else if (getSelectedTestType() === 'sql') {
                testsInput.placeholder = 'Enter SQL test case paths (one per line)\nFormat: sql/.../cases/<name>.sql\nExample:\nsql/_01_object/_01_type/_004_integer/cases/1014.sql';
            } else {
                testsInput.placeholder = 'Enter test case paths (one per line)\nSupported prefixes: shell/, shell_heavy/, shell_perf/\nExample:\nshell/_05_addition/cubridsus1961/cases/cubridsus1961.sh';
            }

            if (testsInputLabel) {
                // Under the full suite the section is in use (its toggle), only the list is off
                testsInputLabel.style.opacity = (disabled && !fullSuite) ? '0.5' : '1';
            }

            // The test type selector stays usable in custom mode (so SQL custom cases
            // can be chosen); only build-only disables it.
            const testTypeSelect = document.getElementById('testTypeSelect');
            if (testTypeSelect) {
                testTypeSelect.disabled = buildOnly;
            }
            const testTypeSection = document.getElementById('testTypeSection');
            if (testTypeSection) {
                testTypeSection.style.opacity = buildOnly ? '0.5' : '1';
            }
        }

        // The branch matters wherever the request picks it: manual commits, official builds
        // (whose release line has its own testcases branch), and the full SQL suite
        // Every request that runs testcases picks them: branch, and testcase version per build.
        // Custom scripts bring their own case; build-only runs none.
        function isTcBranchSectionVisible() {
            return !isBuildOnlyActive() && (isOfficialSource() || !isCustomMode());
        }

        function applyTcBranchSectionState() {
            const section = document.getElementById('tcBranchSection');
            if (!section) return;
            section.style.display = isTcBranchSectionVisible() ? 'block' : 'none';

            // Swap the remembered branch when the test type (and therefore the repo) changes.
            const testType = getSelectedTestType();
            const input = document.getElementById('tcBranchInput');
            if (input && testType !== tcBranchInputTestType) {
                tcBranchByTestType[tcBranchInputTestType] = (input.value || '').trim() || DEFAULT_TC_BRANCH;
                input.value = tcBranchByTestType[testType] || DEFAULT_TC_BRANCH;
                tcBranchInputTestType = testType;
            }

            const icon = document.getElementById('tcBranchInfoIcon');
            if (icon) {
                const meta = TC_REPOS[testType];
                icon.setAttribute('title',
                    `Selects the branch in the TC repository ${meta.repo}. Default: ${DEFAULT_TC_BRANCH}.\n\nRepo: ${meta.url}`);
            }
            updateTcBranchHint();
            scheduleTcInfo();
        }

        function updateTcBranchHint() {
            const hint = document.getElementById('tcBranchHint');
            if (!hint) return;
            const series = selectedOfficialSeries();
            if (isOfficialSource() && tcBranchSuggested && series.length === 1) {
                hint.textContent = `Matches the selected ${series[0]} build. Edit to test with another branch.`;
                hint.style.display = 'block';
            } else if (isOfficialSource() && series.length > 1) {
                hint.textContent = `The selected builds are of ${series.join(', ')}; all are tested with this one branch.`;
                hint.style.display = 'block';
            } else {
                hint.style.display = 'none';
            }
        }

        function updateSqlFullSuiteNote() {
            const note = document.getElementById('sqlFullSuiteNote');
            if (!note) return;
            if (!isSqlFullSuiteActive()) {
                note.style.display = 'none';
                return;
            }
            const branch = (document.getElementById('tcBranchInput') || {}).value || DEFAULT_TC_BRANCH;
            note.innerHTML = `Every SQL case of <code>${escapeHtml(branch.trim() || DEFAULT_TC_BRANCH)}</code> `
                + '(about 17,700 on develop), for each build: run as CTP batches of whole sql/ directories, '
                + 'as cubridci does, then the failed cases one by one.';
            note.style.display = 'block';
        }

        function applyBuildOnlyState() {
            const section = document.getElementById('buildOnlySection');
            const toggle = document.getElementById('buildOnlyToggle');
            const available = isBuildOnlyAvailable();

            if (section) {
                section.style.display = available ? 'block' : 'none';
            }
            if (toggle) {
                toggle.disabled = !available;
                if (!available && toggle.checked) {
                    toggle.checked = false;
                }
            }

            const enabled = isBuildOnlyActive();
            const fields = document.getElementById('buildOnlyFields');
            if (fields) {
                fields.style.display = enabled ? 'block' : 'none';
            }

            setSectionDisabled(document.getElementById('workerSection'), enabled);
            setSectionDisabled(document.getElementById('callbackUrlGroup'), enabled);
            setSectionDisabled(document.getElementById('testCasesSection'), enabled);

            const callbackInput = document.getElementById('callbackUrl');
            if (callbackInput) {
                callbackInput.disabled = enabled;
            }

            const workerInput = document.getElementById('newWorkerInput');
            if (workerInput) {
                workerInput.disabled = enabled;
            }

            const buildOnlyInputs = [
                document.getElementById('buildUploadHost'),
                document.getElementById('buildUploadPort'),
                document.getElementById('buildUploadUser'),
                document.getElementById('buildUploadPassword'),
                document.getElementById('buildUploadRemoteDir')
            ];
            buildOnlyInputs.forEach(input => {
                if (input) input.disabled = !enabled;
            });

            applyTestCasesDisabledState();
            applyTcBranchSectionState();
        }

        function arrayBufferToBase64(buffer) {
            // Convert ArrayBuffer -> base64 (safe for binary). Size is limited by UI guardrails.
            let binary = '';
            const bytes = new Uint8Array(buffer);
            const chunkSize = 0x8000;
            for (let i = 0; i < bytes.length; i += chunkSize) {
                binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunkSize));
            }
            return btoa(binary);
        }

        function validateAttachmentTargetPath(p) {
            const v = (p || '').trim();
            if (!v) return 'Path is required';
            if (v.startsWith('/')) return 'Must be a relative path (no leading /)';
            if (v.includes('\\')) return 'Backslashes are not allowed';
            if (v.includes('\0')) return 'NUL byte not allowed';
            if (/\s/.test(v)) return 'Whitespace not allowed in path';
            // Keep in sync with backend: disallow characters that break safe shell embedding
            if (/[\'\"\`\$]/.test(v)) return 'Quotes/backticks/$ are not allowed in path';
            const parts = v.split('/').filter(Boolean);
            if (parts.some(seg => seg === '.' || seg === '..')) return 'Path traversal not allowed (..)';
            return null;
        }

        function renderCustomScriptAttachments() {
            const list = document.getElementById('customScriptAttachmentsList');
            if (!list) return;
            updateCustomScriptAttachmentsSummary();

            if (!customScriptAttachments.length) {
                list.innerHTML = '<div style="color: var(--text-secondary);">No attachments selected.</div>';
                return;
            }

            const rows = customScriptAttachments.map((a, idx) => {
                const err = validateAttachmentTargetPath(a.targetPath);
                const errHtml = err ? `<div style="color: var(--error); font-size: 0.85rem; margin-top: 0.25rem;">${escapeHtml(err)}</div>` : '';
                return `
                    <div style="border: 1px solid #333; border-radius: 6px; padding: 0.75rem; margin-bottom: 0.5rem; background: rgba(0,0,0,0.2);">
                        <div style="display: flex; justify-content: space-between; gap: 0.75rem; align-items: center;">
                            <div style="min-width: 0;">
                                <div style="font-weight: 600; color: var(--text-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap;">
                                    ${escapeHtml(a.name)} <span style="color: var(--text-secondary); font-weight: normal;">(${Math.ceil(a.size / 1024)} KB)</span>
                                </div>
                                <div style="margin-top: 0.35rem;">
                                    <label style="display:block; color: var(--text-secondary); font-size: 0.85rem; margin-bottom: 0.25rem;">Target path (relative)</label>
                                    <input type="text" class="form-input" data-attach-idx="${idx}" value="${escapeAttr(a.targetPath)}" style="width: 100%;">
                                    ${errHtml}
                                </div>
                            </div>
                            <button class="control-btn" data-attach-remove="${idx}" style="white-space: nowrap;">Remove</button>
                        </div>
                    </div>
                `;
            }).join('');

            const loadingNote = customScriptAttachmentsLoading > 0
                ? `<div style="color: var(--text-secondary); margin-top: 0.25rem;">Reading ${customScriptAttachmentsLoading} file(s)...</div>`
                : '';

            list.innerHTML = rows + loadingNote;

            // Wire input edits and removals
            list.querySelectorAll('input[data-attach-idx]').forEach(el => {
                el.addEventListener('input', () => {
                    const idx = parseInt(el.getAttribute('data-attach-idx'), 10);
                    if (!Number.isFinite(idx) || !customScriptAttachments[idx]) return;
                    customScriptAttachments[idx].targetPath = el.value;
                    // Re-render to reflect validation state
                    renderCustomScriptAttachments();
                });
            });
            list.querySelectorAll('button[data-attach-remove]').forEach(btn => {
                btn.addEventListener('click', () => {
                    const idx = parseInt(btn.getAttribute('data-attach-remove'), 10);
                    if (!Number.isFinite(idx)) return;
                    customScriptAttachments.splice(idx, 1);
                    renderCustomScriptAttachments();
                });
            });
        }

        function updateCustomScriptAttachmentsSummary() {
            const el = document.getElementById('customScriptAttachmentsSummary');
            if (!el) return;
            const count = (customScriptAttachments || []).length;
            const totalBytes = (customScriptAttachments || []).reduce((sum, a) => sum + (a && a.size ? a.size : 0), 0);
            const kb = Math.ceil(totalBytes / 1024);
            if (count === 0) {
                el.textContent = 'No files selected.';
                return;
            }
            el.textContent = `${count} file(s), ${kb} KB total`;
        }

        async function onCustomScriptAttachmentsSelected(e) {
            const files = Array.from((e && e.target && e.target.files) ? e.target.files : []);
            // Append to existing list (do not replace)

            // Guardrails aligned with backend limits
            const maxFiles = 20;
            const maxBytes = 5 * 1024 * 1024;
            const existingCount = (customScriptAttachments || []).length;
            const existingBytes = (customScriptAttachments || []).reduce((sum, a) => sum + (a && a.size ? a.size : 0), 0);
            if (existingCount + files.length > maxFiles) {
                showToast(`Too many files: ${existingCount + files.length}. Max is ${maxFiles}.`, 'error');
                renderCustomScriptAttachments();
                if (e && e.target) e.target.value = '';
                return;
            }
            const totalBytes = files.reduce((sum, f) => sum + (f && f.size ? f.size : 0), 0);
            if (existingBytes + totalBytes > maxBytes) {
                showToast(`Attachments too large: ${Math.ceil((existingBytes + totalBytes) / 1024)} KB. Max is ${Math.ceil(maxBytes / 1024)} KB.`, 'error');
                renderCustomScriptAttachments();
                if (e && e.target) e.target.value = '';
                return;
            }

            customScriptAttachmentsLoading = files.length;
            renderCustomScriptAttachments();

            for (const f of files) {
                try {
                    // If user re-selects the same file (name+size) and targetPath is default, skip to avoid duplicates.
                    const already = (customScriptAttachments || []).some(a =>
                        a && a.name === f.name && a.size === f.size && a.targetPath === f.name
                    );
                    if (already) {
                        showToast(`Skipped duplicate file: ${f.name}`, 'info');
                        continue;
                    }
                    const buf = await new Promise((resolve, reject) => {
                        const reader = new FileReader();
                        reader.onload = () => resolve(reader.result);
                        reader.onerror = () => reject(reader.error || new Error('File read error'));
                        reader.readAsArrayBuffer(f);
                    });
                    const b64 = arrayBufferToBase64(buf);
                    (customScriptAttachments || []).push({
                        name: f.name,
                        size: f.size,
                        targetPath: f.name,
                        contentBase64: b64
                    });
                } catch (err) {
                    showToast(`Failed to read file ${f.name}: ${err && err.message ? err.message : String(err)}`, 'error');
                } finally {
                    customScriptAttachmentsLoading = Math.max(0, customScriptAttachmentsLoading - 1);
                    renderCustomScriptAttachments();
                }
            }

            // Allow picking the same file again later by resetting the input value
            if (e && e.target) e.target.value = '';
        }

        // Load commits from report-server GitHub proxy
        async function loadCommits() {
            if (isLoadingCommits) return;
            isLoadingCommits = true;
            const branch = DEFAULT_CUBRID_BRANCH;

            const commitList = document.getElementById('commitList');
            if (currentPage === 1) {
                commitList.innerHTML = '<div class="spinner"></div>';
            }

            try {
                const response = await fetch(`/api/github/commits?sha=${encodeURIComponent(branch)}&per_page=30&page=${currentPage}`);
                if (!response.ok) {
                    const errorText = await response.text();
                    throw new Error(errorText || 'Failed to fetch commits');
                }
                
                const data = await response.json();
                if (data.commitBuildMode) {
                    builderCommitBuildMode = data.commitBuildMode;
                    updateBaselineDisplay();
                }
                
                if (currentPage === 1) {
                    commits = data;
                    commitList.innerHTML = '';
                } else {
                    commits = [...commits, ...data];
                }

                renderCommits();
                scheduleTcInfo(0);
                currentPage++;
                
                // Show Load More button if we got a full page of results (30 commits)
                const loadMoreBtn = document.getElementById('loadMoreBtn');
                if (loadMoreBtn) {
                    loadMoreBtn.style.display = data.length === 30 ? 'block' : 'none';
                }
                
                showToast(`Loaded commits from branch ${branch}`, 'success');
            } catch (error) {
                console.error('Error loading commits:', error);
                commitList.innerHTML = '<p style="color: var(--error);">Failed to load commits. Please try again.</p>';
                showToast(error && error.message ? error.message : 'Failed to load commits', 'error');
            } finally {
                isLoadingCommits = false;
            }
        }

        // Load more commits
        function loadMoreCommits() {
            loadCommits();
        }

        // Render commits
        function renderCommits() {
            const commitList = document.getElementById('commitList');
            const existingCount = commitList.querySelectorAll('.commit-item').length;
            
            commits.slice(existingCount).forEach((commit, index) => {
                const commitElement = createCommitElement(commit, existingCount + index);
                commitList.appendChild(commitElement);
            });
        }

        // Create commit element
        function createCommitElement(commit, index) {
            const div = document.createElement('div');
            div.className = 'commit-item';
            div.dataset.sha = commit.sha;
            
            const checkbox = document.createElement('input');
            checkbox.type = 'checkbox';
            checkbox.className = 'commit-checkbox';
            checkbox.id = `commit-${index}`;
            checkbox.onchange = () => toggleCommit(commit.sha);
            
            const info = document.createElement('div');
            info.className = 'commit-info';

            const shaDiv = document.createElement('div');
            shaDiv.className = 'commit-sha';

            const shaLink = document.createElement('a');
            shaLink.href = `https://github.com/CUBRID/cubrid/commit/${commit.sha}`;
            shaLink.target = '_blank';
            shaLink.rel = 'noopener noreferrer';
            shaLink.textContent = commit.sha.substring(0, 8);
            shaLink.title = commit.sha;
            shaLink.addEventListener('click', (event) => event.stopPropagation());

            shaDiv.appendChild(shaLink);

            const messageDiv = document.createElement('div');
            messageDiv.className = 'commit-message';
            messageDiv.textContent = commit.commit.message.split('\n')[0];

            const authorDiv = document.createElement('div');
            authorDiv.className = 'commit-author';
            authorDiv.textContent = `${commit.commit.author.name} - ${formatDate(commit.commit.author.date)}`;

            info.appendChild(shaDiv);
            info.appendChild(messageDiv);
            info.appendChild(authorDiv);
            
            div.appendChild(checkbox);
            div.appendChild(info);
            // Testcase version of this commit (head / pin), shown once it is selected
            div.appendChild(createTcToggle(commit.sha));
            
            div.onclick = (e) => {
                if (e.target.type !== 'checkbox') {
                    checkbox.checked = !checkbox.checked;
                    toggleCommit(commit.sha);
                }
            };
            
            return div;
        }

        // Toggle commit selection
        function toggleCommit(sha) {
            const element = document.querySelector(`[data-sha="${sha}"]`);
            if (selectedCommits.has(sha)) {
                selectedCommits.delete(sha);
                if (element) element.classList.remove('selected');
            } else {
                selectedCommits.add(sha);
                if (element) element.classList.add('selected');
            }
            updateCommitCount();
        }

        // Update commit count display
        function updateCommitCount() {
            if (isOfficialSource()) {
                renderOfficialSelection();
                return;
            }
            let count = 0;
            if (commitMode === 'select') {
                count = selectedCommits.size;
            } else if (commitMode === 'manual') {
                count = document.getElementById('manualCommitInput').value.split(/[\,\n]/).filter(s => s.trim()).length;
            } else if (commitMode === 'pr') {
                const prVal = (document.getElementById('prNumberInput').value || '').trim();
                count = prVal && /^\d+$/.test(prVal) ? 1 : 0;
            }
            
            const selectedCountSpan = document.getElementById('selectedCount');
            if (selectedCountSpan) {
                selectedCountSpan.textContent = count;
            }
            updateBaselineDisplay();
            refreshTcView();
            if (isTcBranchSectionVisible() && currentEngineBuilds().some(b => !b.pr && TC_HEX.test(b.key) && rowOf(b.key) === undefined)) {
                scheduleTcInfo();
            }
        }

        async function refreshBuilderCommitMode() {
            try {
                const response = await fetch('/api/builder/health');
                if (!response.ok) return;
                const data = await response.json();
                builderCommitBuildMode = data.commitBuildMode || null;
                vmTesterNodes = Array.isArray(data.vmTesterNodes) ? data.vmTesterNodes : [];
                if (!vmTestersTouched) {
                    loadDefaultVmTesters(vmTesterNodes.slice());
                }
                consumerQueue = data.consumerQueue && typeof data.consumerQueue === 'object' ? data.consumerQueue : null;
                updateExecutionModeState();
                if (!baselineModeTouched && builderCommitBuildMode) {
                    const checkoutRadio = document.getElementById('buildModeCheckout');
                    const baselineRadio = document.getElementById('buildModeBaseline');
                    if (builderCommitBuildMode === 'baseline_cherrypick' && baselineRadio) {
                        baselineRadio.checked = true;
                    } else if (checkoutRadio) {
                        checkoutRadio.checked = true;
                    }
                }
                updateBaselineDisplay();
            } catch (e) {
                // Ignore health fetch errors; baseline stays visible by default
            }
        }

        // Update baseline commit display
        function updateBaselineDisplay() {
            const baselineContainer = document.getElementById('baselineInfo');
            const baselineValue = document.getElementById('baselineSha');
            if (!baselineContainer || !baselineValue) return;

            const selectedBuildMode = (document.querySelector('input[name="buildMode"]:checked') || {}).value || 'checkout';
            const baselineEnabled = selectedBuildMode === 'baseline_cherrypick';

            baselineContainer.classList.remove('has-baseline', 'baseline-error');
            baselineValue.textContent = '';
            baselineValue.style.display = '';
            baselineValue.hidden = !baselineEnabled;
            if (!baselineEnabled) return;

            if (commitMode !== 'select') {
                baselineValue.textContent = 'Baseline: Available in Browse & Select mode.';
                return;
            }

            if (selectedCommits.size === 0) {
                baselineValue.textContent = 'Baseline: Select commits to determine baseline.';
                return;
            }

            let earliestCommit = null;
            let earliestTimestamp = Infinity;

            commits.forEach((commit) => {
                if (!selectedCommits.has(commit.sha)) return;
                const dateStr = commit && commit.commit && commit.commit.author && commit.commit.author.date;
                const ts = dateStr ? Date.parse(dateStr) : NaN;

                if (Number.isFinite(ts)) {
                    if (ts < earliestTimestamp) {
                        earliestCommit = commit;
                        earliestTimestamp = ts;
                    }
                } else if (!earliestCommit) {
                    // Fallback: keep the first selected commit if timestamps are unavailable.
                    earliestCommit = commit;
                }
            });

            if (!earliestCommit) {
                baselineValue.textContent = 'Baseline: Select commits to determine baseline.';
                return;
            }

            const parent = Array.isArray(earliestCommit.parents) && earliestCommit.parents.length > 0 ? earliestCommit.parents[0] : null;
            if (!parent || !parent.sha) {
                baselineValue.textContent = 'Baseline: Unable to determine baseline for selected commits.';
                baselineContainer.classList.add('baseline-error');
                return;
            }

            baselineValue.appendChild(document.createTextNode('Baseline: '));

            const link = document.createElement('a');
            link.href = `https://github.com/CUBRID/cubrid/commit/${parent.sha}`;
            link.target = '_blank';
            link.rel = 'noopener noreferrer';
            link.textContent = parent.sha.substring(0, 8);
            link.title = parent.sha;

            const note = document.createElement('span');
            note.className = 'baseline-note';
            note.textContent = ' (parent of earliest selected commit)';

            baselineValue.appendChild(link);
            baselineValue.appendChild(note);
            baselineContainer.classList.add('has-baseline');
        }

        // Select all commits
        function selectAllCommits() {
            commits.forEach(commit => {
                selectedCommits.add(commit.sha);
                const element = document.querySelector(`[data-sha="${commit.sha}"]`);
                if (element) {
                    element.classList.add('selected');
                    element.querySelector('.commit-checkbox').checked = true;
                }
            });
            updateCommitCount();
            showToast(`Selected all ${commits.length} commits`, 'info');
        }

        // Deselect all commits
        function deselectAllCommits() {
            selectedCommits.clear();
            document.querySelectorAll('.commit-item').forEach(item => {
                item.classList.remove('selected');
                item.querySelector('.commit-checkbox').checked = false;
            });
            updateCommitCount();
            showToast('Deselected all commits', 'info');
        }

        // Set commit mode (called from HTML onclick)
        function setCommitMode(mode) {
            commitMode = mode;

            // Update button states
            document.getElementById('selectModeBtn').classList.remove('active');
            document.getElementById('manualModeBtn').classList.remove('active');
            const prBtn = document.getElementById('prModeBtn');
            if (prBtn) prBtn.classList.remove('active');
            const customBtn = document.getElementById('customScriptModeBtn');
            if (customBtn) customBtn.classList.remove('active');

            // Hide all sections first
            document.getElementById('selectCommits').style.display = 'none';
            document.getElementById('manualCommits').style.display = 'none';
            const prSection = document.getElementById('prCommits');
            if (prSection) prSection.style.display = 'none';
            const customSection = document.getElementById('customScriptCommits');
            if (customSection) customSection.style.display = 'none';

            // Show selected section and activate button
            if (mode === 'select') {
                document.getElementById('selectModeBtn').classList.add('active');
                document.getElementById('selectCommits').style.display = 'block';
            } else if (mode === 'manual') {
                document.getElementById('manualModeBtn').classList.add('active');
                document.getElementById('manualCommits').style.display = 'block';
            } else if (mode === 'pr') {
                if (prBtn) prBtn.classList.add('active');
                if (prSection) prSection.style.display = 'block';
            } else if (mode === 'custom') {
                if (customBtn) customBtn.classList.add('active');
                if (customSection) customSection.style.display = 'block';
            }

            applyTestCasesDisabledState();
            applyTcBranchSectionState();
            applyCustomFieldsForTestType();

            updateCommitCount();
            const modeLabelMap = {
                select: 'Browse & Select',
                manual: 'Manual Input',
                pr: 'PR Number',
                custom: 'Custom Script'
            };
            showToast(`Switched to ${modeLabelMap[mode] || mode} mode`, 'info');
        }

        // ---- Build source: build from source / official build ----

        function setBuildSource(source) {
            buildSource = source === 'official' ? 'official' : 'source';
            const official = isOfficialSource();
            const radio = document.getElementById(official ? 'buildSourceOfficial' : 'buildSourceSource');
            if (radio && !radio.checked) radio.checked = true;

            const sourcePanel = document.getElementById('sourceBuildPanel');
            const officialPanel = document.getElementById('officialBuildPanel');
            if (sourcePanel) sourcePanel.style.display = official ? 'none' : 'block';
            if (officialPanel) officialPanel.style.display = official ? 'block' : 'none';
            // Building options do not apply to a published build
            ['buildModeSection', 'reuseArtifactsSection', 'skipCiBuildsSection'].forEach(id => {
                const el = document.getElementById(id);
                if (el) el.style.display = official ? 'none' : '';
            });

            if (official) {
                if (officialBuildsState === 'idle' || officialBuildsState === 'error') {
                    loadOfficialBuilds();
                }
                suggestTcBranchForOfficialBuilds();
            } else if (tcBranchSuggested) {
                // The branch was only matched to the official builds: building commits starts from the default again
                setTcBranchValue(DEFAULT_TC_BRANCH);
                tcBranchSuggested = false;
            }

            applyBuildOnlyState();
            applyCustomFieldsForTestType();
            updateCommitCount();
        }

        async function loadOfficialBuilds(refresh = false) {
            const list = document.getElementById('officialBuildList');
            officialBuildsState = 'loading';
            if (list) list.innerHTML = '<div class="spinner"></div>';
            try {
                const response = await fetch(`/api/official-builds${refresh ? '?refresh=1' : ''}`);
                const text = await response.text();
                let data = null;
                try { data = JSON.parse(text); } catch { /* shown below */ }
                if (!response.ok || !data || !Array.isArray(data.builds)) {
                    throw new Error((data && data.error) || text || `HTTP ${response.status}`);
                }
                officialBuilds = data.builds;
                officialSeries = Array.isArray(data.series) ? data.series : [];
                officialStoreUrl = data.storeUrl || '';
                officialBuildsState = 'loaded';

                const storeLink = document.getElementById('officialStoreLink');
                if (storeLink && officialStoreUrl) storeLink.href = officialStoreUrl;
                if (!officialSeriesSelected || !officialSeries.includes(officialSeriesSelected)) {
                    officialSeriesSelected = officialSeries.includes(DEFAULT_OFFICIAL_SERIES)
                        ? DEFAULT_OFFICIAL_SERIES
                        : (officialSeries[0] || null);
                }
                // The first time: the newest build of the default line, ready to send
                if (!officialDefaultApplied && selectedOfficialBuilds.size === 0) {
                    const latest = latestOfficialBuild(officialSeriesSelected);
                    if (latest) selectedOfficialBuilds.add(latest);
                }
                officialDefaultApplied = true;
                renderOfficialSeries();
                renderOfficialList();
                renderOfficialSelection();
                if (data.stale) {
                    showToast('The build store did not answer; showing the last list it gave', 'warning');
                }
            } catch (error) {
                officialBuildsState = 'error';
                console.error('Error loading official builds:', error);
                if (list) {
                    list.innerHTML = '';
                    const empty = document.createElement('div');
                    empty.className = 'official-empty';
                    empty.textContent = `Could not list the official builds: ${error.message}. `;
                    const retry = document.createElement('button');
                    retry.type = 'button';
                    retry.className = 'control-btn';
                    retry.textContent = 'Retry';
                    retry.addEventListener('click', () => loadOfficialBuilds(true));
                    empty.appendChild(retry);
                    list.appendChild(empty);
                }
                showToast('Failed to load official builds', 'error');
            }
        }

        function renderOfficialSeries() {
            const picker = document.getElementById('officialSeriesPicker');
            if (!picker) return;
            picker.innerHTML = '';
            const counts = new Map();
            officialBuilds.forEach(b => counts.set(b.series, (counts.get(b.series) || 0) + 1));
            officialSeries.forEach((series, i) => {
                const chip = document.createElement('button');
                chip.type = 'button';
                chip.className = 'series-chip';
                chip.setAttribute('role', 'radio');
                const checked = series === officialSeriesSelected;
                chip.setAttribute('aria-checked', checked ? 'true' : 'false');
                // Roving tabindex: one stop for the group, arrows move within it
                chip.tabIndex = checked ? 0 : -1;
                chip.dataset.series = series;
                chip.textContent = series;
                const count = document.createElement('span');
                count.className = 'series-count';
                count.textContent = counts.get(series) || 0;
                chip.appendChild(count);
                chip.addEventListener('click', () => selectOfficialSeries(series));
                chip.addEventListener('keydown', (e) => {
                    const step = (e.key === 'ArrowRight' || e.key === 'ArrowDown') ? 1
                        : (e.key === 'ArrowLeft' || e.key === 'ArrowUp') ? -1 : 0;
                    if (!step) return;
                    e.preventDefault();
                    const next = officialSeries[(i + step + officialSeries.length) % officialSeries.length];
                    selectOfficialSeries(next);
                    const nextChip = picker.querySelector(`[data-series="${next}"]`);
                    if (nextChip) nextChip.focus();
                });
                picker.appendChild(chip);
            });
        }

        function selectOfficialSeries(series) {
            officialSeriesSelected = series;
            renderOfficialSeries();
            renderOfficialList();
        }

        // Version order (11.5.0.10000 after 11.5.0.9999), as the Builder orders builds
        function compareOfficialVersions(a, b) {
            const pa = a.split(/[.-]/).slice(0, 4).map(Number);
            const pb = b.split(/[.-]/).slice(0, 4).map(Number);
            for (let i = 0; i < 4; i++) {
                if (pa[i] !== pb[i]) return pa[i] - pb[i];
            }
            return a.localeCompare(b);
        }

        // The highest version of a line. The list is in Last Modified order, which a directory
        // touched on the store again (a re-upload) would put first without it being the newest.
        function latestOfficialBuild(series) {
            let latest = null;
            officialBuilds.forEach(b => {
                if (b.series === series && (!latest || compareOfficialVersions(b.version, latest) > 0)) latest = b.version;
            });
            return latest;
        }

        function formatRelativeAge(iso) {
            const ts = Date.parse(iso || '');
            if (!Number.isFinite(ts)) return '';
            const hours = Math.floor((Date.now() - ts) / 3600000);
            if (hours < 1) return 'just now';
            if (hours < 24) return hours === 1 ? '1 hour ago' : `${hours} hours ago`;
            const days = Math.floor(hours / 24);
            if (days === 1) return '1 day ago';
            if (days < 60) return `${days} days ago`;
            const months = Math.floor(days / 30.44);
            if (months < 24) return `${months} months ago`;
            return `${Math.floor(days / 365.25)} years ago`;
        }

        function renderOfficialList() {
            const list = document.getElementById('officialBuildList');
            if (!list || officialBuildsState !== 'loaded') return;
            const filter = ((document.getElementById('officialBuildFilter') || {}).value || '').trim().toLowerCase();
            const inSeries = officialBuilds.filter(b => b.series === officialSeriesSelected);
            const newest = latestOfficialBuild(officialSeriesSelected);
            const shown = filter
                ? inSeries.filter(b => b.version.toLowerCase().includes(filter) || b.commit.includes(filter))
                : inSeries;

            list.innerHTML = '';
            if (shown.length === 0) {
                const empty = document.createElement('div');
                empty.className = 'official-empty';
                empty.textContent = filter
                    ? `No ${officialSeriesSelected} build matches "${filter}".`
                    : `No ${officialSeriesSelected || ''} builds in the build store.`;
                list.appendChild(empty);
                return;
            }
            shown.forEach((build) => {
                const selected = selectedOfficialBuilds.has(build.version);
                const row = document.createElement('div');
                row.className = 'commit-item official-item' + (selected ? ' selected' : '');
                row.dataset.version = build.version;
                row.setAttribute('role', 'option');
                row.setAttribute('aria-selected', selected ? 'true' : 'false');

                const checkbox = document.createElement('input');
                checkbox.type = 'checkbox';
                checkbox.className = 'commit-checkbox';
                checkbox.checked = selected;
                checkbox.setAttribute('aria-label', `Select ${build.version}`);
                checkbox.addEventListener('change', () => toggleOfficialBuild(build.version));

                const info = document.createElement('div');
                info.className = 'commit-info';
                const version = document.createElement('div');
                version.className = 'official-version';
                version.textContent = build.version;
                if (build.version === newest) {
                    const badge = document.createElement('span');
                    badge.className = 'official-badge';
                    badge.textContent = 'Latest';
                    version.appendChild(badge);
                }
                const meta = document.createElement('div');
                meta.className = 'official-meta';
                const when = build.lastModified ? new Date(build.lastModified) : null;
                meta.appendChild(document.createTextNode(when
                    ? `${when.toLocaleString(undefined, { year: 'numeric', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' })} · ${formatRelativeAge(build.lastModified)} · `
                    : 'Date unknown · '));
                const commitLink = document.createElement('a');
                commitLink.href = `https://github.com/CUBRID/cubrid/commit/${encodeURIComponent(build.commit)}`;
                commitLink.target = '_blank';
                commitLink.rel = 'noopener noreferrer';
                commitLink.textContent = build.commit;
                commitLink.title = 'Commit on GitHub';
                commitLink.addEventListener('click', (e) => e.stopPropagation());
                meta.appendChild(commitLink);
                info.appendChild(version);
                info.appendChild(meta);

                row.appendChild(checkbox);
                row.appendChild(info);
                row.appendChild(createTcToggle(build.commit.toLowerCase()));
                row.addEventListener('click', (e) => {
                    if (e.target !== checkbox) toggleOfficialBuild(build.version);
                });
                list.appendChild(row);
            });
        }

        function toggleOfficialBuild(version) {
            if (selectedOfficialBuilds.has(version)) {
                selectedOfficialBuilds.delete(version);
            } else {
                selectedOfficialBuilds.add(version);
            }
            const row = document.querySelector(`.official-item[data-version="${version}"]`);
            if (row) {
                const selected = selectedOfficialBuilds.has(version);
                row.classList.toggle('selected', selected);
                row.setAttribute('aria-selected', selected ? 'true' : 'false');
                const cb = row.querySelector('.commit-checkbox');
                if (cb) cb.checked = selected;
            }
            renderOfficialSelection();
        }

        function clearOfficialBuilds() {
            selectedOfficialBuilds.clear();
            renderOfficialList();
            renderOfficialSelection();
        }

        // Selected builds as removable chips: a selection may span release lines the list is not showing
        function renderOfficialSelection() {
            const chips = document.getElementById('officialSelectedChips');
            const count = document.getElementById('officialSelectedCount');
            if (count) count.textContent = selectedOfficialBuilds.size;
            if (chips) {
                chips.innerHTML = '';
                selectedOfficialBuilds.forEach(version => {
                    const chip = document.createElement('span');
                    chip.className = 'official-chip';
                    chip.appendChild(document.createTextNode(version));
                    const remove = document.createElement('button');
                    remove.type = 'button';
                    remove.textContent = '×';
                    remove.setAttribute('aria-label', `Remove ${version}`);
                    remove.addEventListener('click', () => toggleOfficialBuild(version));
                    chip.appendChild(remove);
                    chips.appendChild(chip);
                });
            }
            suggestTcBranchForOfficialBuilds();
            scheduleTcInfo();
        }

        function selectedOfficialSeries() {
            const series = new Set();
            selectedOfficialBuilds.forEach(v => {
                const m = /^(\d+\.\d+)\./.exec(v);
                if (m) series.add(m[1]);
            });
            // In the store's order (newest line first)
            return officialSeries.filter(s => series.has(s));
        }

        // The testcases branch of a release line: develop for the newest line in the store, release/<x.y> before it
        function testcaseBranchForSeries(series) {
            if (officialSeries.length > 0 && series === officialSeries[0]) return DEFAULT_TC_BRANCH;
            return `release/${series}`;
        }

        function setTcBranchValue(branch) {
            const input = document.getElementById('tcBranchInput');
            if (input) input.value = branch;
            tcBranchByTestType.shell = branch;
            tcBranchByTestType.sql = branch;
        }

        function suggestTcBranchForOfficialBuilds() {
            if (isOfficialSource() && !tcBranchTouched) {
                const series = selectedOfficialSeries();
                if (series.length === 1) {
                    setTcBranchValue(testcaseBranchForSeries(series[0]));
                    tcBranchSuggested = true;
                }
            }
            updateTcBranchHint();
            updateSqlFullSuiteNote();
        }

        // Toggle advanced configuration panel
        function toggleAdvanced() {
            const panel = document.getElementById('advancedPanel');
            const collapsed = !panel || panel.style.display === 'none' || !panel.style.display;
            setAdvancedExpanded(collapsed, true);
        }

        // Callback URL now lives in the advanced panel, so validation failures need
        // to be able to open it; `notify` keeps the toast for explicit user toggles.
        function setAdvancedExpanded(expanded, notify = false) {
            const panel = document.getElementById('advancedPanel');
            const icon = document.querySelector('.toggle-icon');
            if (!panel) return;
            if (expanded) {
                panel.style.display = 'block';
                if (icon) icon.textContent = '▲';
                if (notify) showToast('Advanced configuration expanded', 'info');
            } else {
                panel.style.display = 'none';
                if (icon) icon.textContent = '▼';
                if (notify) showToast('Advanced configuration collapsed', 'info');
            }
        }


        // Load sample tests
        function loadSampleTests() {
            const sampleTests = [
                'shell/_05_addition/cubridsus1961/cases/cubridsus1961.sh',
                'shell/_06_issues/_12_2h/bug_bts_9521_1/cases/bug_bts_9521_1.sh',
                'shell/_06_issues/_17_1h/cbrd_20867/cases/cbrd_20867.sh',
                'shell/_06_issues/_25_1h/cbrd_26020/cases/cbrd_26020.sh',
                'shell/_28_features_844/issue_10984_query_profiling/_03_mixed_test/_07_show_columns/cases/_07_show_columns.sh',
                'shell/_08_shard/_50_cubridsus/bug_bts_10130/cases/bug_bts_10130.sh',
                'shell/_10_plcsql/bug_fix/cbrd_25894/cases/cbrd_25894.sh',
                'shell/_38_fig/cbrd_24882/vacuumdb/cases/vacuumdb.sh',
                // Examples for the additional supported roots:
                'shell_heavy/_99_heavy/example/cases/example_heavy.sh',
                'shell_perf/_99_perf/example/cases/example_perf.sh'
            ];
            
            document.getElementById('testsInput').value = sampleTests.join('\n');
            showToast('Loaded sample test cases', 'success');
        }

        // Add worker with health check validation
        async function addWorker() {
            const input = document.getElementById('newWorkerInput');
            const workerIp = input.value.trim();
            
            if (!workerIp) {
                showToast('Please enter a worker IP', 'warning');
                return;
            }
            
            if (workers.includes(workerIp)) {
                showToast('Worker already exists', 'warning');
                return;
            }
            
            // Health check validation
            showToast('Checking worker health...', 'info');
            try {
                const response = await fetch(`/api/tester/health?ip=${encodeURIComponent(workerIp)}`);
                if (!response.ok) {
                    throw new Error('Worker is not responsive');
                }
                const data = await response.json();
                if (data.error || data.status !== 'healthy') {
                    throw new Error('Worker health check failed');
                }
                if (data.executionMode === 'vm') {
                    throw new Error('it is a VM tester; add it under Execution Mode = VM');
                }
                
                workers.push(workerIp);
                renderWorkers();
                input.value = '';
                showToast(`Added worker: ${workerIp}`, 'success');
            } catch (error) {
                showToast(`Cannot add worker ${workerIp}: ${error.message}`, 'error');
            }
        }

        // Add a VM tester after checking that it is up and runs execution_mode=vm
        async function addVmTester() {
            const input = document.getElementById('newVmTesterInput');
            const address = input.value.trim();
            if (!address) {
                showToast('Please enter a VM tester address (host:port)', 'warning');
                return;
            }
            if (vmTesters.includes(address)) {
                showToast('VM tester already listed', 'warning');
                return;
            }
            showToast('Checking VM tester...', 'info');
            try {
                const response = await fetch(`/api/tester/health?ip=${encodeURIComponent(address)}`);
                if (!response.ok) {
                    throw new Error('it is not responding');
                }
                const data = await response.json();
                if (data.error || data.status !== 'healthy') {
                    throw new Error('its health check failed');
                }
                if (data.executionMode !== 'vm') {
                    throw new Error('it runs ' + (data.executionMode || 'docker') + ' mode, not vm');
                }
                vmTesters.push(address);
                vmTestersTouched = true;
                renderVmTesters();
                updateExecutionModeState();
                input.value = '';
                showToast(`Added VM tester: ${address}`, 'success');
            } catch (error) {
                showToast(`Cannot add VM tester ${address}: ${error.message}`, 'error');
            }
        }

        function removeVmTester(index) {
            const removed = vmTesters.splice(index, 1);
            vmTestersTouched = true;
            renderVmTesters();
            updateExecutionModeState();
            if (removed.length) showToast(`Removed VM tester: ${removed[0]}`, 'info');
        }

        function renderVmTesters() {
            const list = document.getElementById('vmTesterList');
            if (!list) return;
            list.innerHTML = vmTesters.map((address, i) => `
                <div class="worker-chip">
                    ${escapeHtml(address)}
                    <span class="worker-remove" onclick="removeVmTester(${i})">×</span>
                </div>
            `).join('');
        }

        // Remove worker
        function removeWorker(element) {
            const chip = element.parentElement;
            const workerIp = chip.textContent.replace('×', '').trim();
            workers = workers.filter(w => w !== workerIp);
            renderWorkers();
            showToast(`Removed worker: ${workerIp}`, 'info');
        }

        // Render workers
        function renderWorkers() {
            const workerList = document.getElementById('workerList');
            workerList.innerHTML = workers.map(worker => `
                <div class="worker-chip">
                    ${worker}
                    <span class="worker-remove" onclick="removeWorker(this)">×</span>
                </div>
            `).join('');
        }

        // Validate callback URL
        function validateCallbackUrl() {
            const url = document.getElementById('callbackUrl').value;
            try {
                new URL(url);
                return true;
            } catch {
                showToast('Invalid callback URL format', 'warning');
                return false;
            }
        }

        // Resolve a branch (or any ref) to its head commit SHA via the GitHub proxy.
        async function resolveBranchHeadCommit(branch) {
            const response = await fetch(`/api/github/commit/${encodeURIComponent(branch)}`);
            if (!response.ok) {
                throw new Error(`Failed to resolve the latest commit on branch '${branch}'`);
            }
            const commit = await response.json();
            if (!commit || !commit.sha) {
                const detail = (commit && commit.message) ? ` (${commit.message})` : '';
                throw new Error(`Could not resolve the latest commit on branch '${branch}'${detail}`);
            }
            return commit.sha;
        }

        // Validate commits exist
        async function validateCommits(commitShas) {
            const validationPromises = commitShas.map(async (sha) => {
                try {
                    const response = await fetch(`/api/github/validate/${encodeURIComponent(sha)}`);
                    if (!response.ok) {
                        return { sha, valid: false };
                    }
                    const payload = await response.json();
                    return { sha, valid: !!payload.valid };
                } catch {
                    return { sha, valid: false };
                }
            });
            
            const results = await Promise.all(validationPromises);
            const invalid = results.filter(r => !r.valid).map(r => r.sha);
            
            if (invalid.length > 0) {
                showToast(`Invalid commits: ${invalid.join(', ')}`, 'error');
                return false;
            }
            
            return true;
        }

        function validateTestPathsForSubmit(tests) {
            const invalid = [];
            if (!isCustomMode() && getSelectedTestType() === 'sql') {
                for (const t of (tests || [])) {
                    const v = (t || '').trim();
                    if (!v) continue;

                    // Enforce strict SQL test case paths: sql/.../cases/<name>.sql
                    if (!v.startsWith('sql/') || !v.includes('/cases/') || !v.endsWith('.sql')) {
                        invalid.push(v);
                        continue;
                    }
                    // No query strings or whitespace
                    if (v.includes('?') || /\s/.test(v)) {
                        invalid.push(v);
                        continue;
                    }
                }
                if (invalid.length > 0) {
                    throw new Error(
                        `Invalid SQL test path(s): ${invalid.join(', ')}. ` +
                        `Expected paths starting with sql/, containing /cases/, and ending with .sql.`
                    );
                }
                return;
            }
            const allowedRoots = ['shell/', 'shell_heavy/', 'shell_perf/'];
            for (const t of (tests || [])) {
                const v = (t || '').trim();
                if (!v) continue;
                if (v === 'custom_script_test') continue;

                // Enforce strict filesystem-like shell test paths.
                // Reject anything that doesn't start with an allowed shell root (this also rejects URLs/report links).
                if (!allowedRoots.some(r => v.startsWith(r))) {
                    invalid.push(v);
                    continue;
                }
                // No query strings or whitespace
                if (v.includes('?') || /\s/.test(v)) {
                    invalid.push(v);
                    continue;
                }
                // Require .sh to avoid passing arbitrary strings
                if (!v.endsWith('.sh')) {
                    invalid.push(v);
                    continue;
                }
            }
            if (invalid.length > 0) {
                throw new Error(
                    `Invalid test path(s): ${invalid.join(', ')}. ` +
                    `Expected filesystem test paths starting with shell/, shell_heavy/, or shell_perf/ (ending with .sh).`
                );
            }
        }

        function buildUploadPayload() {
            const host = (document.getElementById('buildUploadHost').value || '').trim();
            const portRaw = (document.getElementById('buildUploadPort').value || '').trim();
            const username = (document.getElementById('buildUploadUser').value || '').trim();
            const password = (document.getElementById('buildUploadPassword').value || '');
            const remoteDir = (document.getElementById('buildUploadRemoteDir').value || '').trim();

            if (!host) throw new Error('Destination host is required for build-only upload');
            if (!username) throw new Error('Username is required for build-only upload');
            if (!password) throw new Error('Password is required for build-only upload');

            let port = 22;
            if (portRaw) {
                port = parseInt(portRaw, 10);
                if (!Number.isFinite(port) || port < 1 || port > 65535) {
                    throw new Error('Destination port must be between 1 and 65535');
                }
            }

            return {
                host,
                port,
                username,
                password,
                remoteDir
            };
        }

        function redactBuildUpload(payload) {
            if (!payload || typeof payload !== 'object') return payload;
            const copy = JSON.parse(JSON.stringify(payload));
            if (copy.buildUpload && copy.buildUpload.password) {
                copy.buildUpload.password = '***';
            }
            return copy;
        }

        // Submit build request
        async function submitBuildRequest() {
            const button = document.getElementById('submitButton');
            button.disabled = true;
            button.textContent = 'Processing...';
            
            try {
                const official = isOfficialSource();
                const buildOnly = isBuildOnlyActive();
                const fullSuite = isSqlFullSuiteActive();
                const customMode = isCustomMode();
                const manualCubridBranch = (!official && commitMode === 'manual')
                    ? getSelectedCubridBranch({ syncInput: true })
                    : null;
                const manualTcBranch = isTcBranchSectionVisible()
                    ? getSelectedTcBranch({ syncInput: true })
                    : null;

                if (!isBuildOnlyAvailable() && isBuildOnlyEnabled()) {
                    throw new Error(official
                        ? 'Build-only mode does not apply to an official build'
                        : 'Build-only mode is not available in Custom Script mode');
                }

                // Gather official builds, commits or PR
                let payloadCommits = [];
                let prNumberPayload = null;
                let officialVersions = null;
                if (official) {
                    if (officialBuildsState === 'loading') {
                        throw new Error('The official builds are still loading');
                    }
                    officialVersions = Array.from(selectedOfficialBuilds);
                    if (officialVersions.length === 0) throw new Error('Please select at least one official build');
                } else if (commitMode === 'select') {
                    payloadCommits = Array.from(selectedCommits);
                    if (payloadCommits.length === 0) throw new Error('Please select at least one commit');
                } else if (commitMode === 'manual') {
                    const manualInput = document.getElementById('manualCommitInput').value;
                    payloadCommits = manualInput.split(/[\,\n]/)
                        .map(s => s.trim())
                        .filter(s => s.length > 0);
                    if (payloadCommits.length === 0) {
                        // No commit given: fall back to the head of the selected CUBRID branch.
                        const branch = manualCubridBranch || DEFAULT_CUBRID_BRANCH;
                        showToast(`Resolving the latest commit on ${branch}...`, 'info');
                        const headSha = await resolveBranchHeadCommit(branch);
                        payloadCommits = [headSha];
                        document.getElementById('manualCommitInput').value = headSha;
                        updateCommitCount();
                        showToast(`Using latest commit on ${branch}: ${headSha.substring(0, 12)}`, 'info');
                    } else {
                        // Validate manual commits
                        showToast('Validating commits...', 'info');
                        const valid = await validateCommits(payloadCommits);
                        if (!valid) {
                            throw new Error('Invalid commits detected');
                        }
                    }
                } else if (commitMode === 'pr') {
                    const prVal = (document.getElementById('prNumberInput').value || '').trim();
                    if (!prVal || !/^\d+$/.test(prVal)) throw new Error('Please enter a valid PR number');
                    prNumberPayload = prVal;
                } else if (commitMode === 'custom') {
                    // Custom script mode - handle commit/PR input
                    const customCommitInput = (document.getElementById('customScriptCommitInput').value || '').trim();
                    if (customCommitInput) {
                        // Check if it's a PR reference (e.g., "pr:6402" or just "6402")
                        const prMatch = customCommitInput.match(/^(?:pr:)?(\d+)$/i);
                        if (prMatch) {
                            prNumberPayload = prMatch[1];
                        } else {
                            // Treat as commit SHA
                            payloadCommits = [customCommitInput];
                        }
                    } else {
                        // No commit specified - use the latest commit from develop
                        // Need at least one commit, so we'll use a placeholder that builder can resolve
                        payloadCommits = [DEFAULT_CUBRID_BRANCH];
                    }
                }

                // Check if custom script mode is enabled
                let customScriptContent = null;
                let customScriptTestPath = null;
                let customSqlScript = null;
                let customSqlAnswer = null;
                const isCustomSqlMode = customMode && getSelectedTestType() === 'sql';

                // Gather tests
                const testsInput = document.getElementById('testsInput').value;
                let tests = testsInput.split('\n')
                    .map(s => s.trim())
                    .filter(s => s.length > 0);

                if (!buildOnly) {
                    if (customMode) {
                        if (isCustomSqlMode) {
                            // Ad-hoc SQL case: script + expected answer
                            customSqlScript = document.getElementById('customSqlScriptContent').value.trim();
                            customSqlAnswer = document.getElementById('customSqlAnswerContent').value;
                            if (!customSqlScript) {
                                throw new Error('SQL Script Contents is required in Custom Script mode (SQL)');
                            }
                            if (!customSqlAnswer || !customSqlAnswer.trim()) {
                                throw new Error('Expected Answer Contents is required in Custom Script mode (SQL)');
                            }
                            tests = ['custom_script_test'];
                        } else {
                            customScriptContent = document.getElementById('customScriptContent').value.trim();
                            customScriptTestPath = document.getElementById('customScriptTestPath').value.trim();

                            if (!customScriptContent) {
                                throw new Error('Custom script content is required in Custom Script mode');
                            }

                            // If custom test path is provided, use it; otherwise use placeholder
                            if (customScriptTestPath) {
                                tests = [customScriptTestPath];
                            } else {
                                // No test path provided - use placeholder for custom script only mode
                                tests = ['custom_script_test'];
                            }
                        }
                    } else if (fullSuite) {
                        // The Builder lists every case of the testcases branch
                        tests = [];
                    } else {
                        if (tests.length === 0) {
                            throw new Error('Please enter at least one test case');
                        }
                    }

                    // Validate test paths (prevent accidental report URLs)
                    validateTestPathsForSubmit(tests);

                    // Validate custom attachments (shell custom mode only)
                    if (customMode && !isCustomSqlMode) {
                        if (customScriptAttachmentsLoading > 0) {
                            throw new Error(`Attachments are still loading (${customScriptAttachmentsLoading} file(s)). Please wait.`);
                        }
                        for (const a of (customScriptAttachments || [])) {
                            const err = validateAttachmentTargetPath(a.targetPath);
                            if (err) {
                                throw new Error(`Invalid attachment path '${a.targetPath}': ${err}`);
                            }
                        }
                    }
                } else {
                    tests = [];
                }
                
                // Validate callback URL
                if (!validateCallbackUrl()) {
                    setAdvancedExpanded(true);
                    throw new Error('Invalid callback URL');
                }
                
                // Build request payload
                const payload = {
                    tests: tests,
                    callbackUrl: document.getElementById('callbackUrl').value,
                    buildType: document.getElementById('buildType').value,
                    timeout: parseInt(document.getElementById('timeout').value),
                    runMode: document.getElementById('runMode').value,
                    minRuns: parseInt(document.getElementById('minRuns').value),
                    maxRuns: parseInt(document.getElementById('maxRuns').value),
                    buildOnly: buildOnly
                };
                // Mark SQL requests explicitly (including custom SQL); shell stays the implicit default
                if (!buildOnly && getSelectedTestType() === 'sql') {
                    payload.testType = 'sql';
                }
                if (manualCubridBranch) {
                    payload.cubridBranch = manualCubridBranch;
                }
                if (manualTcBranch) {
                    payload[TC_REPOS[getSelectedTestType()].payloadKey] = manualTcBranch;
                }
                if (!buildOnly) {
                    // Testcase version per build; nothing for the default (branch head for all)
                    Object.assign(payload, tcRequestFields());
                }
                const executionMode = getSelectedExecutionMode();
                if (executionMode === 'vm') {
                    if (!buildOnly && vmTesters.length === 0) {
                        throw new Error('Add at least one VM tester');
                    }
                    payload.executionMode = 'vm';
                    if (!buildOnly) {
                        payload.workerIps = vmTesters.slice();
                    }
                } else if (executionMode === 'consumer') {
                    // The VMs come from the Builder's consumer queue
                    payload.executionMode = 'consumer';
                } else if (!buildOnly) {
                    payload.workerIps = workers;
                    if (getSelectedTestType() === 'shell') {
                        payload.shellStorage = document.getElementById('shellStorage').value;
                    }
                }
                if (fullSuite) {
                    payload.sqlFullSuite = true;
                }
                if (officialVersions) {
                    payload.officialBuilds = officialVersions;
                } else if (prNumberPayload) {
                    payload.prNumber = prNumberPayload;
                } else {
                    payload.commits = payloadCommits;
                }

                if (!official) {
                    // Advanced: opt this request into workspace reuse. Sent only when the
                    // user asked for it, so leaving it alone keeps the builder's default.
                    if ((document.getElementById('reuseArtifactsToggle') || {}).checked) {
                        payload.reuseArtifacts = true;
                    }
                    // Advanced: build every commit instead of testing GHA CI packages. Sent only
                    // when asked for, so leaving it alone keeps the builder's default (ciBuilds=auto).
                    if ((document.getElementById('skipCiBuildsToggle') || {}).checked) {
                        payload.ciBuilds = 'off';
                    }

                    // Prefer commitBuildMode everywhere; builder also supports use_baseline_cherrypick for backward compatibility.
                    const selectedBuildMode = (document.querySelector('input[name="buildMode"]:checked') || {}).value;
                    if (selectedBuildMode) {
                        payload.commitBuildMode = selectedBuildMode;
                    }
                }

                // Add custom script if in custom mode
                if (!buildOnly && customMode) {
                    if (isCustomSqlMode) {
                        // Ad-hoc SQL case: script + expected answer
                        payload.customSqlScript = customSqlScript;
                        payload.customSqlAnswer = customSqlAnswer;
                    } else if (customScriptContent) {
                        payload.customShellScript = customScriptContent;
                        if (customScriptTestPath) {
                            payload.customScriptTestPath = customScriptTestPath;
                        }
                        if (customScriptAttachments && customScriptAttachments.length > 0) {
                            payload.customAttachments = customScriptAttachments.map(a => ({
                                targetPath: (a.targetPath || '').trim(),
                                contentBase64: a.contentBase64
                            }));
                        }
                    }
                }

                if (buildOnly) {
                    payload.buildUpload = buildUploadPayload();
                }

                // Add environment variables if provided
                const envVars = document.getElementById('envVars').value.trim();
                if (envVars) {
                    try {
                        payload.envVars = JSON.parse(envVars);
                    } catch {
                        throw new Error('Invalid JSON in environment variables');
                    }
                }
                
                // Send request to builder service
                showToast('Sending build request...', 'info');
                const endpoint = payload.prNumber ? '/api/builder/build/pr' : '/api/builder/build';
                const response = await fetch(endpoint, {
                    method: 'POST',
                    headers: {
                        'Content-Type': 'application/json',
                    },
                    body: JSON.stringify(payload)
                });
                
                if (!response.ok) {
                    let errorMessage = `Build request failed: ${response.status} ${response.statusText}`;
                    // Read the body once: response.text() after a failed response.json() threw
                    // "body stream already read" and hid the real error (e.g. the rate limiter's text).
                    // The Builder answers {message}, the gateway's own errors {error}.
                    const errorText = await response.text().catch(() => '');
                    let detail = errorText;
                    try {
                        const errorData = JSON.parse(errorText);
                        detail = errorData.message || errorData.error || errorText;
                    } catch {
                        // not JSON: show the text as it is
                    }
                    if (detail) {
                        errorMessage += `\n${detail}`;
                    }
                    throw new Error(errorMessage);
                }
                
                const result = await response.json();
                
                // Display successful response
                const requestId = result.taskId || result.requestId || 'Unknown';
                const safePayload = redactBuildUpload(payload);
                displayResponse('Build request sent successfully!\n\nRequest ID: ' + requestId + '\n\nStatus: ' + (result.status || 'Processing') + '\n\nPayload:\n' + JSON.stringify(safePayload, null, 2));
                showToast('Build request sent successfully!', 'success');
                
                // Start monitoring with actual request ID
                startStatusMonitoring({
                    ...safePayload,
                    requestId: requestId,
                    taskId: result.taskId
                });
                
            } catch (error) {
                showToast(error.message, 'error');
            } finally {
                button.disabled = false;
                button.textContent = 'Send Build Request';
            }
        }

        // Display response
        function displayResponse(content) {
            document.getElementById('responseDisplay').style.display = 'block';
            document.getElementById('responseContent').textContent = content;
        }

        // Start status monitoring with real-time updates
        // Stops the monitor startStatusMonitoring last started (its log tail): a new monitor left the
        // old one's tail loop writing into the shared log area, and its completion check
        // wrote the old request's "Completed" into the new request's monitor.
        let stopCurrentMonitor = null;

        // options.restore: resuming after a page load, so the request viewed then is viewed again.
        // Otherwise (a submission, a queue click) the monitor views the request it was started for.
        function startStatusMonitoring(request, options = {}) {
            if (stopCurrentMonitor) {
                stopCurrentMonitor();
            }
            const monitor = document.getElementById('statusMonitor');
            const refreshBtn = document.getElementById('refreshStatusBtn');
            const tailBtn = document.getElementById('tailBuilderLogBtn');
            const startTime = new Date();
            
            // Store session data for persistence across page refreshes
            const taskId = request.taskId || request.requestId;
            if (taskId) {
                sessionStorage.setItem('activeTaskId', taskId);
                sessionStorage.setItem('activeRequest', JSON.stringify(request));
            }

            const pinnedTaskId = taskId;
            let viewTaskId = (options.restore && sessionStorage.getItem('viewTaskId')) || pinnedTaskId;
            sessionStorage.setItem('viewTaskId', viewTaskId);
            if (pinnedTaskId && request && typeof request === 'object') {
                requestMetaCache.set(pinnedTaskId, request);
            }

            function parseStartTimeFromRequestId(id) {
                try {
                    // req_YYYYMMDD_HHMMSS_xxxx
                    const m = String(id || '').match(/^req_(\d{8})_(\d{6})_/);
                    if (!m) return null;
                    const d = m[1];
                    const t = m[2];
                    const year = parseInt(d.slice(0, 4));
                    const month = parseInt(d.slice(4, 6)) - 1;
                    const day = parseInt(d.slice(6, 8));
                    const hour = parseInt(t.slice(0, 2));
                    const min = parseInt(t.slice(2, 4));
                    const sec = parseInt(t.slice(4, 6));
                    return new Date(year, month, day, hour, min, sec);
                } catch {
                    return null;
                }
            }

            async function getRequestMeta(id) {
                if (!id) return null;
                if (requestMetaCache.has(id)) return requestMetaCache.get(id);
                try {
                    // request.json is written by builder's LogRotationManager under log/requests/<id>/request.json
                    const resp = await fetch(`/api/log-root/${id}/request.json`);
                    if (!resp.ok) throw new Error('request.json not available');
                    const text = await resp.text();
                    const meta = JSON.parse(text);
                    requestMetaCache.set(id, meta);
                    return meta;
                } catch {
                    return null;
                }
            }

            function getCounts(meta) {
                if (!meta) return { commitCount: null, testCount: null, totalTasks: null };
                const isPr = meta.prNumber !== undefined && meta.prNumber !== null && String(meta.prNumber).trim() !== '';
                const official = Array.isArray(meta.officialBuilds) && meta.officialBuilds.length > 0;
                const commitCount = official ? meta.officialBuilds.length
                    : isPr ? 1 : (Array.isArray(meta.commits) ? meta.commits.length : null);
                // A full SQL suite's cases are listed once the request starts (request.json is rewritten then)
                const testCount = Array.isArray(meta.tests) && (meta.tests.length > 0 || !meta.sqlFullSuite)
                    ? meta.tests.length : null;
                const totalTasks = (commitCount != null && testCount != null)
                    ? (commitCount + (commitCount * testCount))
                    : null;
                return { commitCount, testCount, totalTasks };
            }

            function renderMonitor(meta, id) {
                const started = parseStartTimeFromRequestId(id) || (id === pinnedTaskId ? startTime : null);
                const startedText = started ? started.toLocaleString() : 'Unknown';
                const counts = getCounts(meta);
                const officialBuildsMeta = meta && Array.isArray(meta.officialBuilds) && meta.officialBuilds.length > 0
                    ? meta.officialBuilds : null;
                const commitsLabel = officialBuildsMeta ? 'Official Builds' : 'Commits';
                const commitsText = officialBuildsMeta
                    ? escapeHtml(officialBuildsMeta.length === 1 ? officialBuildsMeta[0] : `${officialBuildsMeta.length} builds`)
                    : (meta && meta.prNumber) ? `PR #${escapeHtml(meta.prNumber)}` : (counts.commitCount != null ? counts.commitCount : 'Unknown');
                const fullSuiteMeta = !!(meta && meta.sqlFullSuite);
                // A full suite says what its number is: SQL cases, run in shards (set once /status has them)
                const testsText = counts.testCount != null
                    ? (fullSuiteMeta ? `${counts.testCount.toLocaleString()} SQL cases (full SQL suite)` : counts.testCount)
                    : (fullSuiteMeta ? 'Full SQL suite (cases listed when it starts)' : 'Unknown');

                monitor.innerHTML = `
                    <div class="info-item">
                        <div class="info-label">Request ID</div>
                        <div class="info-value" id="request-id">${id || ''}</div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">Status</div>
                        <div class="status checking">
                            <span class="status-dot"></span>
                            <span id="status-text">Initializing...</span>
                        </div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">Started</div>
                        <div class="info-value">${startedText}</div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">${commitsLabel}</div>
                        <div class="info-value">${commitsText}</div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">Tests</div>
                        <div class="info-value" id="monitor-tests">${testsText}</div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">Progress</div>
                        <div class="info-value">
                            <div id="progress-details">Preparing build environment...</div>
                            <div id="progress-bar" style="width: 100%; background: #333; height: 8px; border-radius: 4px; margin-top: 4px;">
                                <div id="progress-fill" style="width: 0%; background: var(--primary); height: 100%; border-radius: 4px; transition: width 0.5s ease;"></div>
                            </div>
                        </div>
                    </div>
                `;
            }
            
            // Show the refresh and tail buttons
            if (refreshBtn) {
                refreshBtn.style.display = 'inline-block';
            }
            if (tailBtn) {
                tailBtn.style.display = 'inline-block';
            }

            // Initial render for current view
            renderMonitor(requestMetaCache.get(viewTaskId) || request, viewTaskId);
            
            
            // Polling function for status updates
            async function pollStatus(targetTaskId) {
                try {
                    const id = targetTaskId || viewTaskId || pinnedTaskId;
                    
                    // Poll builder status with taskId if available
                    const statusUrl = id ? 
                        `/api/builder/status?taskId=${id}` : 
                        '/api/builder/status';
                    
                    const response = await fetch(statusUrl);
                    const statusData = await response.json();
                    
                    const statusElement = document.getElementById('status-text');
                    const progressDetails = document.getElementById('progress-details');
                    const progressFill = document.getElementById('progress-fill');
                    const hintEl = document.getElementById('statusMonitorHint');

                    // Update hint based on queue snapshot
                    try {
                        const snap = lastQueueSnapshot;
                        const isRunning = isRunningIn(snap, id);
                        const isPinned = id === pinnedTaskId;
                        
                        if (hintEl) {
                            const isQueued = snap && Array.isArray(snap.queued) && snap.queued.includes(id);
                            if (firstRunningIn(snap) && !isRunning) {
                                // Not viewing a running one
                                let msg = 'Viewing ';
                                if (isQueued) msg += 'queued';
                                else msg += 'previous';
                                msg += ' build. Press <b>Refresh Status</b> to switch to a running build.';
                                hintEl.innerHTML = msg;
                                hintEl.style.display = 'block';
                            } else {
                                hintEl.style.display = 'none';
                            }
                        }
                    } catch {}
                    
                    // Check for completion first
                    if (response.ok && statusData && statusData.status === 'not_found') {
                        // Task not found - check if report exists to confirm completion
                        if (id) {
                            try {
                                const reportResponse = await fetch(`/report?id=${id}`, { method: 'HEAD' });
                                if (reportResponse.ok) {
                                    // Report exists. The Builder also reports a request that failed
                                    // before testing ({status:'error', message}, no results), so check
                                    // results.json before calling it a success.
                                    let failure = null;
                                    try {
                                        const resultsResponse = await fetch(`/api/log-root/${encodeURIComponent(id)}/results.json`);
                                        if (resultsResponse.ok) {
                                            const resultsData = await resultsResponse.json();
                                            const hasResults = Array.isArray(resultsData.results) && resultsData.results.length > 0;
                                            if (resultsData.status === 'error' && !hasResults) {
                                                failure = resultsData.message || 'Request failed';
                                            }
                                        }
                                    } catch (resultsError) {
                                        console.warn('Could not read results.json:', resultsError);
                                    }
                                    if (failure) {
                                        statusElement.textContent = 'Failed';
                                        statusElement.parentElement.className = 'status offline';
                                        progressDetails.textContent = 'Request failed: ' + failure;
                                    } else {
                                        statusElement.textContent = 'Completed';
                                        statusElement.parentElement.className = 'status success';
                                        progressDetails.textContent = 'Request completed - Report available';
                                    }
                                    progressFill.style.width = '100%';
                                    return;
                                }
                            } catch (reportError) {
                                console.warn('Could not check report existence:', reportError);
                            }
                        }
                        
                        // Task not found but no report:
                        // - if it's in the queue snapshot, treat as queued/waiting
                        // - otherwise mark as not found
                        const snap = lastQueueSnapshot;
                        const queuedIdx = (snap && Array.isArray(snap.queued)) ? snap.queued.indexOf(id) : -1;
                        if (queuedIdx >= 0) {
                            statusElement.textContent = `Queued (${queuedIdx + 1})`;
                            statusElement.parentElement.className = 'status checking';
                            progressDetails.textContent = `Waiting in build queue (position ${queuedIdx + 1})`;
                            progressFill.style.width = '0%';
                        } else if (isRunningIn(snap, id)) {
                            // Rare transient case: queue says running but status lookup missed it
                            statusElement.textContent = 'Starting...';
                            statusElement.parentElement.className = 'status checking';
                            progressDetails.textContent = 'Build is starting (initializing)...';
                            progressFill.style.width = '0%';
                        } else {
                            statusElement.textContent = 'Not Found';
                            statusElement.parentElement.className = 'status offline';
                            progressDetails.textContent = 'Build not found (no report yet)';
                            progressFill.style.width = '0%';
                        }
                        return;
                    }
                    
                    if (response.ok && statusData && statusData.status === 'queued') {
                        const pos = statusData.queuePosition;
                        statusElement.textContent = pos ? `Queued (${pos})` : 'Queued';
                        statusElement.parentElement.className = 'status checking';
                        progressDetails.textContent = pos ? `Waiting in build queue (position ${pos})` : 'Waiting in build queue';
                        progressFill.style.width = '0%';
                        return;
                    }
                    if (response.ok && statusData && ['removed', 'cancelled', 'interrupted'].includes(statusData.status)) {
                        // Taken off the queue (or stopped) through /queue/remove, or cut off by a Builder restart
                        const when = statusData.removedAt ? new Date(statusData.removedAt).toLocaleString() : '';
                        const label = { removed: 'Removed', cancelled: 'Cancelled', interrupted: 'Interrupted' }[statusData.status];
                        statusElement.textContent = label;
                        statusElement.parentElement.className = 'status offline';
                        progressDetails.textContent = statusData.status === 'interrupted'
                            ? (statusData.message || 'Interrupted by a Builder restart')
                            : (statusData.status === 'removed' ? 'Removed from the queue' : 'Cancelled while running')
                                + (when ? ` at ${when}` : '') + (statusData.removedBy ? ` by ${statusData.removedBy}` : '');
                        progressFill.style.width = '0%';
                        return;
                    }

                    if (response.ok && statusData) {
                        // Update status based on response
                        if (statusData.status === 'completed') {
                            statusElement.textContent = 'Completed';
                            statusElement.parentElement.className = 'status success';
                            const meta = await getRequestMeta(id);
                            const counts = getCounts(meta);
                            progressDetails.textContent = counts.totalTasks != null
                                ? `All ${counts.totalTasks} tasks completed successfully`
                                : 'Build and tests completed successfully';
                            progressFill.style.width = '100%';
                        } else if (statusData.status === 'failed' || statusData.status === 'error') {
                            statusElement.textContent = 'Failed';
                            statusElement.parentElement.className = 'status offline';
                            progressDetails.textContent = statusData.message || 'Build or tests failed';
                        } else if (statusData.status === 'running' || statusData.status === 'building') {
                            // Update progress details
                            if (statusData.progressSummary && statusData.progressSummary.phase) {
                                const ps = statusData.progressSummary;
                                let phaseText = ps.phase.charAt(0).toUpperCase() + ps.phase.slice(1);
                                if (ps.phase === 'building') phaseText = 'Building...';
                                if (ps.phase === 'testing') phaseText = 'Testing...';
                                if (ps.phase === 'callback') phaseText = 'Finalizing...';
                                
                                statusElement.textContent = phaseText;
                                
                                let taskText = '';
                                const batch = ps.sqlBatch;
                                if (batch && batch.shardRuns > 0) {
                                    // The full SQL suite: N cases in S CTP batches, then the failed ones alone
                                    const builds = Math.max(1, ps.buildsTotal || 1);
                                    const cases = Math.round((ps.testsTotal || 0) / builds);
                                    const testsEl = document.getElementById('monitor-tests');
                                    if (testsEl) {
                                        testsEl.textContent = `${cases.toLocaleString()} SQL cases in ${batch.shards} shard${batch.shards === 1 ? '' : 's'}`
                                            + (builds > 1 ? ` × ${builds} builds` : '') + ' (full SQL suite)';
                                    }
                                }
                                if (batch && batch.shardRuns > 0 && batch.shardRunsDone < batch.shardRuns) {
                                    taskText = `CTP batches: ${batch.shardRunsDone}/${batch.shardRuns} shards done`;
                                } else if (batch && batch.shardRuns > 0 && batch.rerun > 0) {
                                    taskText = `Re-running ${batch.rerun} failed case${batch.rerun === 1 ? '' : 's'} one by one`
                                        + (ps.currentTest ? ` (now ${ps.currentTest.split('/').pop()})` : '');
                                } else if (ps.currentTest) {
                                    taskText = `Test: ${ps.currentTest}`;
                                    if (ps.currentCommit) taskText += ` on ${ps.currentCommit.substring(0, 7)}`;
                                } else if (ps.currentCommit) {
                                    taskText = `Commit: ${ps.currentCommit.substring(0, 7)}`;
                                } else if (ps.phase === 'testing') {
                                    taskText = 'Preparing tests...';
                                } else if (ps.phase === 'building') {
                                    taskText = 'Building sources...';
                                } else {
                                    taskText = 'Processing...';
                                }
                                progressDetails.textContent = taskText;
                            } else if (statusData.currentPhase) {
                                statusElement.textContent = `${statusData.currentPhase}...`;
                                progressDetails.textContent = statusData.currentTask || 
                                    `Processing ${statusData.currentPhase.toLowerCase()}...`;
                            } else {
                                statusElement.textContent = 'Building...';
                                progressDetails.textContent = 'Building commits and running tests...';
                            }
                            
                            // Calculate progress
                            if (statusData.progressSummary && typeof statusData.progressSummary.percent === 'number') {
                                let pct = statusData.progressSummary.percent;
                                // Double safety: never show 100% if status is still running
                                if (pct >= 100) pct = 99;
                                progressFill.style.width = `${pct}%`;
                                
                                const ps = statusData.progressSummary;
                                if (ps.sqlBatch && ps.sqlBatch.shardRuns > 0 && ps.testsTotal > 0) {
                                    // Cases, not tasks: the build counts as a task, which read as one more case
                                    progressDetails.textContent += ` · ${ps.testsCompleted.toLocaleString()}/${ps.testsTotal.toLocaleString()} cases`;
                                } else if (ps.totalTasks > 0) {
                                    progressDetails.textContent += ` (${ps.completedTasks}/${ps.totalTasks})`;
                                }
                            } else if (statusData.progress !== undefined && statusData.progress !== null) {
                                if (typeof statusData.progress === 'number') {
                                    progressFill.style.width = `${statusData.progress}%`;
                                } else if (typeof statusData.progress === 'object') {
                                    // Builder returns a per-commit progress map; show average percent.
                                    const vals = Object.values(statusData.progress)
                                        .map(v => typeof v === 'number' ? v : parseFloat(v))
                                        .filter(v => Number.isFinite(v) && v >= 0);
                                    if (vals.length > 0) {
                                        const avg = vals.reduce((a, b) => a + b, 0) / vals.length;
                                        progressFill.style.width = `${Math.max(0, Math.min(100, avg))}%`;
                                        progressDetails.textContent = `Build progress: ${vals.length} commit(s), avg ${avg.toFixed(0)}%`;
                                    }
                                }
                            } else if (statusData.completedTasks !== undefined && statusData.totalTasks !== undefined) {
                                const progress = (statusData.completedTasks / statusData.totalTasks) * 100;
                                progressFill.style.width = `${progress}%`;
                                progressDetails.textContent = 
                                    `${statusData.completedTasks}/${statusData.totalTasks} tasks completed`;
                            } else {
                                // Estimated progress based on time (simple fallback)
                                const elapsed = (new Date() - startTime) / 1000;
                                const estimatedProgress = Math.min(90, elapsed / 10); // Max 90% until completion
                                progressFill.style.width = `${estimatedProgress}%`;
                            }
                            
                        } else {
                            // Default processing state
                            statusElement.textContent = 'Processing...';
                            progressDetails.textContent = 'Build and test execution in progress...';
                        }
                        
                    } else {
                        // Status API not responding, show generic progress
                        const elapsed = (new Date() - startTime) / 1000;
                        if (elapsed < 60) {
                            statusElement.textContent = 'Building...';
                            progressDetails.textContent = 'Setting up build environment...';
                        } else if (elapsed < 300) {
                            statusElement.textContent = 'Testing...';
                            progressDetails.textContent = 'Compiling and running tests...';
                        } else {
                            statusElement.textContent = 'Processing...';
                            progressDetails.textContent = 'Long-running test execution...';
                        }
                        
                        // Estimated progress
                        const estimatedProgress = Math.min(85, elapsed / 20);
                        progressFill.style.width = `${estimatedProgress}%`;
                    }
                    
                } catch (error) {
                    console.warn('Status polling error:', error);
                    // Continue with generic updates
                    const elapsed = (new Date() - startTime) / 1000;
                    const statusElement = document.getElementById('status-text');
                    const progressDetails = document.getElementById('progress-details');
                    const progressFill = document.getElementById('progress-fill');
                    
                    if (statusElement) {
                        statusElement.textContent = 'Processing...';
                        progressDetails.textContent = 'Build and test execution in progress...';
                        const estimatedProgress = Math.min(80, elapsed / 30);
                        progressFill.style.width = `${estimatedProgress}%`;
                    }
                }
            }

            // Initial status check only (no automatic polling)
            pollStatus(viewTaskId);
            refreshBuildQueue(viewTaskId);

            // Expose a hook so queue auto-refresh can update the monitor on completion without enabling high-frequency polling.
            window.__pollStatus = pollStatus;
            
            // Store intervals for cleanup if needed
            window.statusMonitorIntervals = {};
            
            async function switchToTask(id) {
                if (!id) return;
                viewTaskId = id;
                sessionStorage.setItem('viewTaskId', id);
                await refreshBuildQueue(id);
                const meta = await getRequestMeta(id);
                renderMonitor(meta, id);
                await pollStatus(id);

                // If the log panel is open, re-point it to the newly selected task.
                // Note: selecting a queued item stops the tail timer (logTailActive=false) but the panel stays open,
                // so we must key off panel visibility, not logTailActive.
                const logContainer = document.getElementById('logTailContainer');
                const logPanelOpen = !!(logContainer && logContainer.style.display !== 'none');
                if (logPanelOpen) {
                    // If the selected request is queued (not active), don't tail the currently running log.
                    const snap = lastQueueSnapshot;
                    const isQueued = snap && Array.isArray(snap.queued) && snap.queued.includes(id);
                    const isActive = isRunningIn(snap, id);

                    const logArea = document.getElementById('builderLogArea');
                    if (logArea) {
                        logArea.textContent = isQueued
                            ? `Queued (${snap.queued.indexOf(id) + 1}) - builder.log will appear when this request starts.`
                            : 'Loading log for ' + id + '...';
                    }

                    // Always stop current tail
                    stopBuilderLogTail();

                    // Only tail if the request is active (or if a log already exists)
                    if (isActive) {
                        startBuilderLogTail();
                    }
                }
            }

            // Expose for queue clicks
            window.switchMonitorTask = switchToTask;

            // Make refresh available globally for manual refresh:
            // - refresh queue view
            // - if viewing a queued/previous task, switch to the currently running build
            window.refreshBuildStatus = async () => {
                // User action: clear transient finished marker.
                transientFinishedTaskId = null;
                transientFinishedAtMs = 0;

                const snap = await refreshBuildQueue(viewTaskId);

                // If viewing the pinned build and it no longer runs while others do, switch to the oldest running one.
                const firstRunning = firstRunningIn(snap);
                if (pinnedTaskId && viewTaskId === pinnedTaskId && firstRunning && !isRunningIn(snap, pinnedTaskId)) {
                    await switchToTask(firstRunning);
                    await refreshBuildQueue(firstRunning);
                    return;
                }

                // If builds are running and we're viewing none of them, switch to the oldest running one.
                // If we're already viewing a running build, just refresh status (do NOT cycle to a queued item).
                if (firstRunning) {
                    if (!isRunningIn(snap, viewTaskId)) {
                        await switchToTask(firstRunning);
                        await refreshBuildQueue(firstRunning);
                        return;
                    }
                    await pollStatus(viewTaskId);
                    await refreshBuildQueue(viewTaskId);
                    return;
                }

                // No running build: just refresh the current view
                await pollStatus(viewTaskId);
            };

        // --- Log Tailing Logic ---
        let logTailActive = false;
        let logTailOffset = 0;
        let logTailKnownMtime = 0;
        let logTailTimer = null;
        let lastReportCheckMs = 0;
        let logTailTaskId = null;
        // Bumped at every start/stop: a poll whose fetch was in flight across a restart must not
        // write the other task's content, take its offset, or schedule a second loop.
        let logTailGeneration = 0;
        stopCurrentMonitor = () => stopBuilderLogTail();

        window.toggleBuilderLog = function() {
            const container = document.getElementById('logTailContainer');
            if (container.style.display === 'none') {
                container.style.display = 'block';
                if (!logTailActive) {
                    // If current view is queued, show placeholder instead of tailing another request.
                    const viewId = sessionStorage.getItem('viewTaskId') || sessionStorage.getItem('activeTaskId');
                    const snap = lastQueueSnapshot;
                    const isQueued = viewId && snap && Array.isArray(snap.queued) && snap.queued.includes(viewId);
                    if (isQueued) {
                        const pos = snap.queued.indexOf(viewId) + 1;
                        const titleEl = document.getElementById('builderLogTitle');
                        const areaEl = document.getElementById('builderLogArea');
                        if (titleEl) titleEl.textContent = `${viewId}/builder.log`;
                        if (areaEl) {
                            areaEl.textContent = `Queued (${pos}) - builder.log will appear when this request starts.`;
                        }
                        return;
                    }
                    startBuilderLogTail();
                }
            } else {
                container.style.display = 'none';
                stopBuilderLogTail();
            }
        };

        window.clearBuilderLog = function() {
            document.getElementById('builderLogArea').textContent = '';
            logTailOffset = 0;
            logTailKnownMtime = 0;
        };

        async function startBuilderLogTail() {
            const taskId = sessionStorage.getItem('viewTaskId') || sessionStorage.getItem('activeTaskId');
            if (!taskId) return;

            logTailTaskId = taskId;
            logTailGeneration++;
            document.getElementById('builderLogTitle').textContent = `${taskId}/builder.log`;
            logTailActive = true;
            logTailOffset = 0;
            logTailKnownMtime = 0;
            document.getElementById('builderLogArea').textContent = 'Loading builder.log...';
            
            pollTail();
        }

        function stopBuilderLogTail() {
            logTailActive = false;
            logTailTaskId = null;
            logTailGeneration++;
            if (logTailTimer) {
                clearTimeout(logTailTimer);
                logTailTimer = null;
            }
        }

        async function pollTail() {
            if (!logTailActive) return;

            const taskId = logTailTaskId;
            if (!taskId) {
                stopBuilderLogTail();
                return;
            }
            const generation = logTailGeneration;
            const current = () => logTailActive && generation === logTailGeneration;

            try {
                // 1MB chunks: at the server's 64KB default a 6MB builder.log took ~3 minutes to catch up
                const url = `/log-tail/builder?taskId=${encodeURIComponent(taskId)}&offset=${logTailOffset}&knownMtimeMs=${logTailKnownMtime}&maxBytes=1048576`;
                const response = await fetch(url);
                const data = await response.json();
                if (!current()) return;

                if (data.status === 'ok') {
                    const area = document.getElementById('builderLogArea');
                    const isAtBottom = area.scrollHeight - area.scrollTop <= area.clientHeight + 50;

                    if (logTailOffset === 0 && data.content === '') {
                        area.textContent = 'Waiting for log data...';
                    } else if (logTailOffset === 0) {
                        area.textContent = data.content;
                    } else {
                        area.textContent += data.content;
                    }

                    logTailOffset = data.nextOffset;
                    logTailKnownMtime = data.mtimeMs;

                    if (isAtBottom && data.content.length > 0) {
                        area.scrollTop = area.scrollHeight;
                    }

                    // Adaptive backoff: if no content, wait longer
                    let delay = data.recommendedPollMs || 5000;
                    
                    // Check if the request is finished (load-friendly: infrequent).
                    // IMPORTANT: Do NOT use /report existence as a completion signal; the report can be created
                    // by per-test callbacks while the request is still running.
                    // Instead, consider the request finished only when Builder no longer reports it as running.
                    const now = Date.now();
                    if (now - lastReportCheckMs >= 30000) {
                        lastReportCheckMs = now;
                        try {
                            const statusResp = await fetch(`/api/builder/status?taskId=${taskId}`);
                            const statusJson = await statusResp.json();
                            if (!current()) return;
                            if (statusResp.ok && statusJson && ['not_found', 'removed', 'cancelled', 'interrupted'].includes(statusJson.status)) {
                                console.log('Build completed (builder no longer reports task), stopping log tail.');
                                area.textContent += '\n--- Build Finished (Monitoring Stopped) ---\n';
                                area.scrollTop = area.scrollHeight;
                                stopBuilderLogTail();

                                // Auto-refresh status/progress so the monitor updates without manual click
                                try {
                                    await pollStatus(taskId);
                                    await refreshBuildQueue(taskId);
                                } catch (e) {
                                    console.warn('Failed to auto-refresh after completion:', e);
                                }
                                return;
                            }
                        } catch (e) {
                            // ignore completion check failures; we'll retry later
                        }
                    }

                    logTailTimer = setTimeout(pollTail, delay);
                } else if (data.status === 'not_found') {
                    document.getElementById('builderLogArea').textContent = 'Log file not yet available...';
                    logTailTimer = setTimeout(pollTail, 10000);
                } else {
                    console.warn('Log tail error:', data.message);
                    logTailTimer = setTimeout(pollTail, 15000);
                }
            } catch (err) {
                if (!current()) return;
                console.error('Failed to poll log tail:', err);
                logTailTimer = setTimeout(pollTail, 20000);
            }
        }
    }

        // Show system info modal
        async function showSystemInfo() {
            const modal = document.getElementById('systemInfoModal');
            modal.classList.add('show');
            
            // Load builder info
            loadBuilderInfo();
        }

        // Load builder info
        async function loadBuilderInfo() {
            const builderInfo = document.getElementById('builderInfo');
            builderInfo.innerHTML = '<div class="spinner"></div>';
            
            try {
                // Fetch real builder health and status information
                const response = await fetch('/api/builder/health');
                
                if (!response.ok) {
                    throw new Error(`Builder not accessible: ${response.status} ${response.statusText}`);
                }
                
                const data = await response.json();
                
                // Get additional status info if available
                let statusData = {};
                try {
                    const statusResponse = await fetch('/api/builder/status');
                    if (statusResponse.ok) {
                        statusData = await statusResponse.json();
                    }
                } catch (e) {
                    console.warn('Could not fetch builder status:', e);
                }
                
                // Display real builder information
                builderInfo.innerHTML = `
                    <div class="info-item">
                        <div class="info-label">Status</div>
                        <div class="status ${data.status === 'healthy' ? 'online' : 'offline'}">
                            <span class="status-dot"></span>
                            ${data.status === 'healthy' ? 'Online' : 'Offline'}
                        </div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">Service</div>
                        <div class="info-value">${data.service || 'builder'}</div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">Host</div>
                        <div class="info-value">${window.SERVER_CONFIG.builderHost}:${window.SERVER_CONFIG.builderPort}</div>
                    </div>
                    ${statusData.activeTasks !== undefined ? `
                    <div class="info-item">
                        <div class="info-label">Active Tasks</div>
                        <div class="info-value">${Array.isArray(statusData.activeTasks) ? statusData.activeTasks.length : statusData.activeTasks}</div>
                    </div>
                    ` : ''}
                    ${statusData.queuedRequests !== undefined ? `
                    <div class="info-item">
                        <div class="info-label">Queue Size</div>
                        <div class="info-value">${statusData.queuedRequests}</div>
                    </div>
                    ` : ''}
                    ${data.uptime ? `
                    <div class="info-item">
                        <div class="info-label">Uptime</div>
                        <div class="info-value">${data.uptime}</div>
                    </div>
                    ` : ''}
                    ${data.version ? `
                    <div class="info-item">
                        <div class="info-label">Version</div>
                        <div class="info-value">${data.version}</div>
                    </div>
                    ` : ''}
                `;
                
            } catch (error) {
                console.error('Error loading builder info:', error);
                builderInfo.innerHTML = `
                    <div class="info-item">
                        <div class="info-label">Status</div>
                        <div class="status offline">
                            <span class="status-dot"></span>
                            Connection Failed
                        </div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">Error</div>
                        <div class="info-value" style="color: var(--error);">${error.message}</div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">Host</div>
                        <div class="info-value">${window.SERVER_CONFIG.builderHost}:${window.SERVER_CONFIG.builderPort}</div>
                    </div>
                `;
            }
        }

        // Check tester status
        async function checkTesterStatus() {
            const testerIp = document.getElementById('testerIp').value.trim();
            if (!testerIp) {
                showToast('Please enter tester IP address', 'warning');
                return;
            }
            
            const testerInfo = document.getElementById('testerInfo');
            testerInfo.innerHTML = '<div class="spinner"></div>';
            
            try {
                // Fetch real tester health information
                const response = await fetch(`/api/tester/health?ip=${encodeURIComponent(testerIp)}`);
                
                if (!response.ok) {
                    throw new Error(`Tester not accessible: ${response.status} ${response.statusText}`);
                }
                
                const data = await response.json();
                
                if (data.error) {
                    throw new Error(data.error);
                }
                
                // Display real tester information
                testerInfo.innerHTML = `
                    <div class="info-item">
                        <div class="info-label">Status</div>
                        <div class="status ${data.status === 'healthy' ? 'online' : 'offline'}">
                            <span class="status-dot"></span>
                            ${data.status === 'healthy' ? 'Connected' : 'Disconnected'}
                        </div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">Address</div>
                        <div class="info-value">${testerIp}</div>
                    </div>
                    ${data.service ? `
                    <div class="info-item">
                        <div class="info-label">Service</div>
                        <div class="info-value">${data.service}</div>
                    </div>
                    ` : ''}
                    ${data.version ? `
                    <div class="info-item">
                        <div class="info-label">Version</div>
                        <div class="info-value">${data.version}</div>
                    </div>
                    ` : ''}
                    ${data.platform ? `
                    <div class="info-item">
                        <div class="info-label">Platform</div>
                        <div class="info-value">${data.platform}</div>
                    </div>
                    ` : ''}
                    ${data.cpuCores ? `
                    <div class="info-item">
                        <div class="info-label">CPU Cores</div>
                        <div class="info-value">${data.cpuCores}</div>
                    </div>
                    ` : ''}
                    ${data.memory ? `
                    <div class="info-item">
                        <div class="info-label">Memory</div>
                        <div class="info-value">${data.memory}</div>
                    </div>
                    ` : ''}
                    ${data.uptime ? `
                    <div class="info-item">
                        <div class="info-label">Uptime</div>
                        <div class="info-value">${data.uptime}</div>
                    </div>
                    ` : ''}
                `;
                
                showToast('Tester status retrieved successfully', 'success');
                
            } catch (error) {
                console.error('Error checking tester status:', error);
                testerInfo.innerHTML = `
                    <div class="info-item">
                        <div class="info-label">Status</div>
                        <div class="status offline">
                            <span class="status-dot"></span>
                            Connection Failed
                        </div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">Address</div>
                        <div class="info-value">${testerIp}</div>
                    </div>
                    <div class="info-item">
                        <div class="info-label">Error</div>
                        <div class="info-value" style="color: var(--error);">${error.message}</div>
                    </div>
                `;
                
                showToast(`Failed to connect to tester: ${error.message}`, 'error');
            }
        }

        // Close system info modal
        function closeSystemInfo() {
            document.getElementById('systemInfoModal').classList.remove('show');
        }

        // Load recent reports
        //
        // The list API already returns a verdict and per-status test counts for
        // every request; the old row rendered only the id and a timestamp, so a
        // reader had to open each report to learn whether it passed. Each row now
        // carries its outcome, with an icon and text label beside the color so the
        // verdict never depends on hue alone.
        async function loadRecentReports() {
            const container = document.getElementById('recentReports');
            if (!container) return;

            container.innerHTML = '<div class="spinner"></div>';

            try {
                const res = await fetch('/api/reports?page=1&pageSize=6');
                const data = await res.json();

                if (!data.items || data.items.length === 0) {
                    container.innerHTML = '<p style="color: var(--text-secondary); text-align: center; padding: 2rem;">No reports available yet.<br>Submit a build request to generate reports.</p>';
                    return;
                }

                container.innerHTML = data.items.map(report => {
                    const type = (report.testType || '').toLowerCase();
                    const typeLabel = (type === 'sql' || type === 'shell') ? type.toUpperCase() : '';
                    const when = formatDate(report.modified);
                    const time = new Date(report.modified).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
                    // Build-only requests ran no tests; their "pass" count is the
                    // build row itself, which reads as a contradiction beside a
                    // failed-build verdict. The verdict pill already says the outcome.
                    const counts = report.buildOnly ? null : report.testCounts;
                    const commit = report.firstCommit
                        ? '<code style="color: var(--text-secondary);">' + escapeHtml(report.firstCommit) + '</code>'
                        : '';
                    const modeLabels = { docker: 'Docker', vm: 'VM', consumer: 'VM (regression)', direct: 'Direct', mixed: 'Docker + VM' };
                    const modeLabel = modeLabels[(report.executionMode || '').toLowerCase()] || '';
                    const bits = [when + ' ' + time];
                    if (typeLabel) bits.push(typeLabel);
                    if (modeLabel) bits.push(modeLabel);
                    if (report.buildOnly) bits.push('build-only');

                    return '' +
                        '<div class="report-row">' +
                            '<div class="report-row-main">' +
                                '<a class="report-row-id" href="/report?id=' + encodeURIComponent(report.id) + '" target="_blank" rel="noopener">' +
                                    escapeHtml(report.id) +
                                '</a>' +
                                '<div class="report-row-sub">' +
                                    '<span>' + bits.map(escapeHtml).join(' \u00b7 ') + '</span>' +
                                    (commit ? '<span>' + commit + '</span>' : '') +
                                    countChips(counts) +
                                '</div>' +
                            '</div>' +
                            verdictPill(report.verdict) +
                        '</div>';
                }).join('');
            } catch (e) {
                console.error('Error loading reports:', e);
                container.innerHTML = '<p style="color: var(--st-bad-ink); text-align: center;">Failed to load reports</p>';
                showToast('Failed to load reports', 'error');
            }
        }

        // Refresh reports list
        function refreshReports() {
            showToast('Refreshing reports...', 'info');
            loadRecentReports();
        }

        // View all reports (opens reports page)
        function viewAllReports() {
            window.open('/reports', '_blank');
        }

        // Show toast notification
        function showToast(message, type = 'info') {
            const container = document.getElementById('toastContainer');
            const toast = document.createElement('div');
            toast.className = `toast ${type}`;
            
            const icon = {
                success: '✓',
                error: '✗',
                warning: '⚠',
                info: 'ℹ'
            }[type];
            
            toast.innerHTML = `
                <span style="font-size: 1.25rem;">${icon}</span>
                <span>${message}</span>
            `;
            
            container.appendChild(toast);
            
            setTimeout(() => {
                toast.style.animation = 'fadeOut 0.3s ease-out';
                setTimeout(() => {
                    container.removeChild(toast);
                }, 300);
            }, 3000);
        }

        // Check for active sessions on page load
        async function checkForActiveSessions() {
            try {
                // First check if we have a stored session
                const storedTaskId = sessionStorage.getItem('activeTaskId');
                const storedRequest = sessionStorage.getItem('activeRequest');
                
                if (storedTaskId && storedRequest) {
                    // Check if the stored session is still active
                    const response = await fetch(`/api/builder/status?taskId=${storedTaskId}`);
                    const statusData = await response.json();
                    
                    if (response.ok && (statusData.status === 'running' || statusData.status === 'queued')) {
                        // Session is still active (running, or waiting for a slot), restore the monitoring
                        const request = JSON.parse(storedRequest);
                        startStatusMonitoring(request, { restore: true });
                        showToast('Resumed monitoring active build session', 'info');
                        return;
                    }

                    // Session not running anymore; if report exists, still restore and show as completed.
                    try {
                        const reportResponse = await fetch(`/report?id=${storedTaskId}`, { method: 'HEAD' });
                        if (reportResponse.ok) {
                            const request = JSON.parse(storedRequest);
                            startStatusMonitoring(request, { restore: true });
                            showToast('Restored last build session (completed). Press Refresh to view current running build.', 'info');
                            return;
                        }
                    } catch (e) {
                        // ignore
                    }

                    // Otherwise clear stale storage
                    sessionStorage.removeItem('activeTaskId');
                    sessionStorage.removeItem('activeRequest');
                    sessionStorage.removeItem('viewTaskId');
                }
                
                // Check for any active builds (without taskId)
                const generalResponse = await fetch('/api/builder/status');
                if (generalResponse.ok) {
                    const generalStatus = await generalResponse.json();
                    if (generalStatus.activeTasks && generalStatus.activeTasks.length > 0) {
                        // There are active builds but we don't have session data
                        showToast(`Found ${generalStatus.activeTasks.length} active build(s), but session was lost. You may need to resubmit to monitor progress.`, 'warning');
                    }
                }
            } catch (error) {
                console.warn('Could not check for active sessions:', error);
            }
        }

        // Utility functions
        function escapeHtml(text) {
            const div = document.createElement('div');
            div.textContent = text;
            return div.innerHTML;
        }

        // escapeHtml() goes through textContent/innerHTML, which escapes < > &
        // but leaves quotes intact - so its output breaks out of a quoted
        // attribute. Anything interpolated into an attribute needs this instead.
        function escapeAttr(text) {
            return escapeHtml(text == null ? '' : String(text))
                .replace(/"/g, '&quot;')
                .replace(/'/g, '&#39;');
        }

        // Create a small SQL/SHELL badge for a report row (null when type is unknown)
        function createTestTypeBadge(testType) {
            const type = (testType || '').toString().toLowerCase();
            if (type !== 'sql' && type !== 'shell') return null;
            const badge = document.createElement('span');
            badge.textContent = type.toUpperCase();
            badge.title = type === 'sql' ? 'SQL test report' : 'Shell test report';
            badge.style.cssText = 'display: inline-block; margin-left: 0.5rem; padding: 0.05rem 0.4rem; ' +
                'border-radius: 0.25rem; font-size: 0.7rem; font-weight: 700; letter-spacing: 0.05em; ' +
                (type === 'sql'
                    ? 'background: var(--accent-soft); color: var(--teal-ink); border: 1px solid rgba(60, 90, 120, 0.3);'
                    : 'background: var(--row-hover); color: var(--muted); border: 1px solid var(--line);');
            return badge;
        }

        function formatDate(dateString) {
            const date = new Date(dateString);
            const now = new Date();
            // Calendar days, not 24-hour blocks: a run at 23:00 viewed at 08:00 is "Yesterday"
            const startOfDay = (d) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
            const days = Math.round((startOfDay(now) - startOfDay(date)) / (1000 * 60 * 60 * 24));

            if (days <= 0) return 'Today';
            if (days === 1) return 'Yesterday';
            if (days < 7) return `${days} days ago`;
            if (days < 30) {
                const weeks = Math.floor(days / 7);
                return weeks === 1 ? '1 week ago' : `${weeks} weeks ago`;
            }
            return date.toLocaleDateString();
        }

        // Add fade out animation
        const style = document.createElement('style');
        style.textContent = `
            @keyframes fadeOut {
                from { opacity: 1; transform: translateX(0); }
                to { opacity: 0; transform: translateX(100%); }
            }
        `;
        document.head.appendChild(style);

        /* ---- Outcome-bearing report rows ---------------------------------- */

        const VERDICT_ICON = {
            'verdict-success': '✓',
            'verdict-bug': '✕',
            'verdict-error': '✕',
            'verdict-flaky': '⚠',
            'verdict-unstable': '⚠',
            'verdict-preexisting': '○'
        };

        /**
         * Compact verdict label. The full sentence ("Failure no longer observed
         * after: 8dbc2dc (fixed-runs)") is far too long for a list row - it
         * squeezed the request id down to an ellipsis - so the row shows a short
         * label and keeps the full wording in the tooltip.
         */
        function shortVerdict(verdict) {
            const text = (verdict.text || '').toLowerCase();
            const cls = verdict.class || '';
            // An error's text is a whole message (the tooltip has it): the pill names the kind
            if (cls === 'verdict-error' || text.startsWith('error')) {
                if (text.includes('restarted')) return 'Interrupted';
                if (text.includes('cancel')) return 'Cancelled';
                return 'Error';
            }
            // Build-only requests. "Build successful ... - artifact upload failed": the upload is
            // what needs acting on, so it is checked first.
            if (/uploads? failed/.test(text)) return 'Upload failed';
            if (text.includes('build regression')) return 'Build regression';
            if (text.includes('build fixed')) return 'Build fixed';
            if (text.includes('build failed') || text.includes('builds failed')) return 'Build failed';
            if (text.includes('build successful') || text.includes('builds successful')) return 'Build OK';
            // The class says what kind of verdict it is; the text only tells cases of one kind
            // apart. Matching words across classes labelled "Pass: No failures ..." a Failure,
            // a fix ("Failure no longer reproduced") a Failure, and "Flaky: Mixed pass/fail" a Pass.
            if (cls === 'verdict-success') {
                if (text.includes('no longer') || text.includes('fixed by')) return 'Fixed';
                if (text.includes('not reproduced')) return 'Not reproduced';
                if (text.includes('all runs passed')) return 'Pass (all runs)';
                return 'Pass';
            }
            if (cls === 'verdict-flaky') return 'Flaky';
            if (cls === 'verdict-unstable') return 'Unstable';
            if (cls === 'verdict-preexisting') return 'Pre-existing';
            if (cls === 'verdict-bug') {
                if (text.includes('regression') || text.includes('starting:')) return 'Regression';
                return 'Failure';
            }
            // A verdict without a known class (older reports): its label before the colon
            const label = (verdict.text || '').split(':')[0].trim();
            return label || verdict.text;
        }

        function verdictPill(verdict) {
            if (!verdict || !verdict.text) {
                return '<span class="verdict-pill v-neutral"><span class="vp-icon">○</span>No verdict</span>';
            }
            const cls = (verdict.class || 'verdict-preexisting').replace('verdict-', 'v-');
            const icon = VERDICT_ICON[verdict.class] || '○';
            return '<span class="verdict-pill ' + cls + '" title="' + escapeAttr(verdict.text) + '">' +
                   '<span class="vp-icon">' + icon + '</span><span class="vp-text">' + escapeHtml(shortVerdict(verdict)) + '</span></span>';
        }

        function countChips(counts) {
            if (!counts) return '';
            const parts = [];
            if (counts.pass) parts.push('<span class="rc pass">✓ ' + counts.pass + '</span>');
            if (counts.fail || counts.error) {
                parts.push('<span class="rc fail">✕ ' + ((counts.fail || 0) + (counts.error || 0)) + '</span>');
            }
            if (counts.flaky || counts.unstable) {
                parts.push('<span class="rc shaky">⚠ ' + ((counts.flaky || 0) + (counts.unstable || 0)) + '</span>');
            }
            return parts.length ? '<span class="report-row-counts">' + parts.join('') + '</span>' : '';
        }

        /* ====================================================================
           BUILDER LOG LIGHTBOX
           --------------------------------------------------------------------
           The live <pre> is MOVED into the lightbox rather than copied. The
           tail writer targets #builderLogArea by id and appends to it on every
           poll, so moving the element keeps the log streaming while expanded
           and avoids keeping two copies in sync. On close it goes back to its
           original slot.
           ================================================================== */

        let logLightboxOpen = false;

        /** True when the element is scrolled to (or near) the bottom. */
        function isScrolledToBottom(el) {
            return el.scrollHeight - el.scrollTop <= el.clientHeight + 50;
        }

        function openLogLightbox() {
            if (logLightboxOpen) return;
            const area = document.getElementById('builderLogArea');
            const body = document.getElementById('logLightboxBody');
            const box = document.getElementById('logLightbox');
            if (!area || !body || !box) return;

            // Carry the tailed file name across so the panel says what it shows.
            const srcTitle = document.getElementById('builderLogTitle');
            const dstTitle = document.getElementById('logLightboxTitle');
            if (srcTitle && dstTitle) dstTitle.textContent = srcTitle.textContent || 'Builder Log';

            const wasAtBottom = isScrolledToBottom(area);
            const prevTop = area.scrollTop;

            body.appendChild(area);
            box.hidden = false;
            logLightboxOpen = true;
            // The page behind must not scroll under the overlay.
            document.body.style.overflow = 'hidden';

            // Following the tail is the common case, so keep the view pinned to
            // the end if it was already there.
            area.scrollTop = wasAtBottom ? area.scrollHeight : prevTop;

            const closeBtn = box.querySelector('.log-lightbox-close');
            if (closeBtn) closeBtn.focus();
        }

        function closeLogLightbox() {
            if (!logLightboxOpen) return;
            const area = document.getElementById('builderLogArea');
            const shell = document.getElementById('builderLogShell');
            const box = document.getElementById('logLightbox');
            if (!box) return;

            const wasAtBottom = area ? isScrolledToBottom(area) : true;

            if (area && shell) shell.appendChild(area);
            box.hidden = true;
            logLightboxOpen = false;
            document.body.style.overflow = '';

            if (area && wasAtBottom) area.scrollTop = area.scrollHeight;

            const btn = document.getElementById('builderLogExpandBtn');
            if (btn) btn.focus();
        }

        // Clicking the scrim closes; clicks inside the panel must not bubble out
        // and close it, which is why this tests the event target itself.
        document.addEventListener('click', (e) => {
            if (!logLightboxOpen) return;
            if (e.target && e.target.id === 'logLightbox') closeLogLightbox();
        });

        document.addEventListener('keydown', (e) => {
            if (logLightboxOpen && e.key === 'Escape') {
                e.preventDefault();
                closeLogLightbox();
            }
        });

        window.openLogLightbox = openLogLightbox;
        window.closeLogLightbox = closeLogLightbox;

        // ---- Testcase version per build: branch head (default), TC pin, or one commit ----
        //
        // The Builder decides the testcase commit of each build (TcSelection). Here the user picks
        // it: a request-wide source (head / pin / commit) and, for head and pin, a toggle per
        // selected commit. GET /api/builder/tc-pins gives the branch head and each commit's TC pin
        // row, so the toggles and the map (TcMap) show the exact commits before the request is sent.
        let tcSource = 'head';
        const tcChoiceByCommit = new Map(); // engine commit as listed -> 'head' | 'pin' (overrides tcSource)
        let tcInfo = { key: '', loading: false, head: null, headError: null, pinsApply: true, rows: {}, table: null, error: null };
        let tcInfoTimer = null;
        let tcInfoSeq = 0;
        const TC_HEX = /^[0-9a-f]{7,40}$/;

        function currentTcBranch() {
            const v = ((document.getElementById('tcBranchInput') || {}).value || '').trim();
            return v || DEFAULT_TC_BRANCH;
        }

        function pinsApplyToBranch(branch) {
            return branch === 'develop' || branch.startsWith('feature/');
        }

        function parseManualCommits() {
            const input = document.getElementById('manualCommitInput');
            const seen = new Set();
            return ((input && input.value) || '').split(/[\,\n]/)
                .map(s => s.trim().toLowerCase())
                .filter(s => s.length > 0 && !seen.has(s) && seen.add(s));
        }

        function commitSubject(sha) {
            const c = commits.find(x => x.sha === sha || (sha.length >= 7 && x.sha.startsWith(sha)));
            return c ? c.commit.message.split('\n')[0] : '';
        }

        function prNumberValue() {
            const v = ((document.getElementById('prNumberInput') || {}).value || '').trim();
            return /^\d+$/.test(v) ? v : null;
        }

        // The builds the request would test, oldest first: {key, label, sub, href, pr}
        function currentEngineBuilds() {
            if (isOfficialSource()) {
                return Array.from(selectedOfficialBuilds).sort(compareOfficialVersions).map((v) => {
                    const b = officialBuilds.find(x => x.version === v);
                    const commit = (b && b.commit) || v.split('-').pop();
                    return { key: commit.toLowerCase(), label: v, sub: `commit ${commit}`,
                        href: `https://github.com/CUBRID/cubrid/commit/${commit}` };
                });
            }
            if (commitMode === 'select') {
                return commits.filter(c => selectedCommits.has(c.sha)).reverse().map(c => ({
                    key: c.sha, label: c.sha.substring(0, 8), sub: c.commit.message.split('\n')[0],
                    href: `https://github.com/CUBRID/cubrid/commit/${c.sha}`
                }));
            }
            if (commitMode === 'manual') {
                return parseManualCommits().map(sha => ({
                    key: sha, label: TC_HEX.test(sha) ? sha.substring(0, 10) : sha,
                    sub: commitSubject(sha) || (TC_HEX.test(sha) ? '' : 'not a commit hash'),
                    href: TC_HEX.test(sha) ? `https://github.com/CUBRID/cubrid/commit/${sha}` : null
                }));
            }
            if (commitMode === 'pr') {
                const pr = prNumberValue();
                return pr ? [{ key: `pr${pr}`, label: `PR #${pr}`, sub: 'its head, built as is', pr: true,
                    href: `https://github.com/CUBRID/cubrid/pull/${pr}` }] : [];
            }
            return [];
        }

        // The commits whose pin rows the toggles need: the selected ones first, then (Browse &
        // Select) the newest listed ones, so a toggle is ready the moment a commit is selected.
        // One lookup takes at most TC_LOOKUP_MAX.
        const TC_LOOKUP_MAX = 150;
        function tcLookupCommits() {
            if (isOfficialSource()) return currentEngineBuilds().map(b => b.key).slice(0, TC_LOOKUP_MAX);
            if (commitMode === 'manual') return parseManualCommits().filter(s => TC_HEX.test(s)).slice(0, TC_LOOKUP_MAX);
            if (commitMode !== 'select') return [];
            const out = commits.filter(c => selectedCommits.has(c.sha)).map(c => c.sha);
            for (const c of commits) {
                if (out.length >= TC_LOOKUP_MAX) break;
                if (!selectedCommits.has(c.sha)) out.push(c.sha);
            }
            return out.slice(0, TC_LOOKUP_MAX);
        }

        function rowOf(key) {
            const k = (key || '').toLowerCase();
            return Object.prototype.hasOwnProperty.call(tcInfo.rows, k) ? tcInfo.rows[k] : undefined;
        }

        function tcChoiceFor(key) {
            if (tcSource === 'commit') return 'commit';
            return tcChoiceByCommit.get(key) || tcSource;
        }

        function scheduleTcInfo(delay = 250) {
            clearTimeout(tcInfoTimer);
            tcInfoTimer = setTimeout(fetchTcInfo, delay);
        }

        async function fetchTcInfo() {
            if (!isTcBranchSectionVisible()) {
                refreshTcView();
                return;
            }
            const testType = getSelectedTestType();
            const branch = currentTcBranch();
            const lookup = tcLookupCommits();
            const key = `${testType}|${branch}|${lookup.slice().sort().join(',')}`;
            if (key === tcInfo.key && !tcInfo.error) {
                refreshTcView();
                return;
            }
            const seq = ++tcInfoSeq;
            const sameRepo = tcInfo.key.split('|').slice(0, 2).join('|') === `${testType}|${branch}`;
            tcInfo = Object.assign({}, tcInfo, { key, loading: true, error: null,
                head: sameRepo ? tcInfo.head : null, rows: sameRepo ? tcInfo.rows : {} });
            refreshTcView();
            try {
                const params = new URLSearchParams({ testType, branch, commits: lookup.join(',') });
                const resp = await fetch(`/api/builder/tc-pins?${params.toString()}`);
                const data = await resp.json().catch(() => ({}));
                if (seq !== tcInfoSeq) return;
                if (!resp.ok) throw new Error(data.error || `HTTP ${resp.status}`);
                tcInfo = {
                    key, loading: false, head: data.head || null, headError: data.headError || null,
                    pinsApply: data.pinsApply !== false, rows: data.rows || {}, table: data.table || null,
                    error: data.tableError ? `TC pin table: ${data.tableError}` : null, repo: data.repo
                };
            } catch (e) {
                if (seq !== tcInfoSeq) return;
                tcInfo = Object.assign({}, tcInfo, { loading: false, error: `Could not read testcase commits: ${e.message}` });
            }
            refreshTcView();
        }

        function developTableStart() {
            const branches = (tcInfo.table && tcInfo.table.branches) || [];
            const dev = branches.find(b => b.branch === 'develop');
            return dev ? `${dev.oldestBuild} (${String(dev.oldestMerged || '').substring(0, 10)})` : '11.5.0.3320 (2026-12-09)';
        }

        function setTcSource(source) {
            tcSource = source === 'pin' || source === 'commit' ? source : 'head';
            tcChoiceByCommit.clear();
            const radio = document.querySelector(`input[name="tcSource"][value="${tcSource}"]`);
            if (radio && !radio.checked) radio.checked = true;
            refreshTcView();
        }

        // One build's toggle: all builds the same again folds back into the request-wide source
        function setTcChoice(key, choice) {
            tcChoiceByCommit.set(key, choice);
            const builds = currentEngineBuilds();
            const choices = builds.map(b => tcChoiceFor(b.key));
            if (builds.length > 0 && choices.every(c => c === choices[0])) {
                tcSource = choices[0];
                tcChoiceByCommit.clear();
                const radio = document.querySelector(`input[name="tcSource"][value="${tcSource}"]`);
                if (radio) radio.checked = true;
            }
            refreshTcView();
        }

        function keepNoRowBuildsOnHead() {
            currentEngineBuilds().forEach((b) => {
                if (tcChoiceFor(b.key) === 'pin' && rowOf(b.key) === null) tcChoiceByCommit.set(b.key, 'head');
            });
            refreshTcView();
        }

        function createTcToggle(key) {
            const wrap = document.createElement('div');
            wrap.className = 'tc-toggle';
            wrap.dataset.key = key;
            wrap.setAttribute('role', 'radiogroup');
            wrap.setAttribute('aria-label', `Testcase version of ${key.substring(0, 10)}`);
            // A click here picks a testcase version; it must not (de)select the commit
            wrap.addEventListener('click', e => e.stopPropagation());
            ['head', 'pin'].forEach((choice) => {
                const btn = document.createElement('button');
                btn.type = 'button';
                btn.className = `tc-opt tc-opt-${choice}`;
                btn.dataset.choice = choice;
                btn.setAttribute('role', 'radio');
                const k = document.createElement('span');
                k.className = 'tc-opt-k';
                k.textContent = choice === 'head' ? 'head' : 'pin';
                const sha = document.createElement('span');
                sha.className = 'tc-opt-sha';
                btn.appendChild(k);
                btn.appendChild(sha);
                btn.addEventListener('click', () => {
                    if (!btn.disabled) setTcChoice(key, choice);
                });
                wrap.appendChild(btn);
            });
            updateTcToggle(wrap);
            return wrap;
        }

        function updateTcToggle(wrap) {
            const key = wrap.dataset.key;
            const choice = tcChoiceFor(key);
            const row = rowOf(key);
            const head = wrap.querySelector('.tc-opt-head');
            const pin = wrap.querySelector('.tc-opt-pin');
            const branch = currentTcBranch();
            head.querySelector('.tc-opt-sha').textContent = tcInfo.head ? tcInfo.head.substring(0, 7) : (tcInfo.loading ? '…' : '—');
            head.title = tcInfo.head
                ? `Branch head: ${branch} at ${tcInfo.head} (the same for every build)`
                : (tcInfo.headError || `Branch head of ${branch}`);
            let pinSha = '—';
            let pinTitle;
            let pinDisabled = false;
            if (!pinsApplyToBranch(branch)) {
                pinDisabled = true;
                pinSha = 'n/a';
                pinTitle = `TC pins are for the develop and feature/* testcase branches; this request takes ${branch}`;
            } else if (tcInfo.error && row === undefined) {
                pinDisabled = true;
                pinTitle = tcInfo.error;
            } else if (row === undefined) {
                pinSha = tcInfo.loading ? '…' : '—';
                pinTitle = 'Reading the TC pin table…';
            } else if (row === null) {
                pinDisabled = choice !== 'pin';
                pinSha = 'none';
                pinTitle = `No TC pin row for this commit: the develop table starts at ${developTableStart()}, and commits off develop and feature/* have none`;
            } else if (row.error) {
                pinDisabled = true;
                pinTitle = row.error;
            } else {
                pinSha = row.tc ? row.tc.substring(0, 7) : 'none';
                pinTitle = `TC pin: row ${row.build} (${row.state}, ${row.branch}) -> ${row.tc}`;
            }
            pin.querySelector('.tc-opt-sha').textContent = pinSha;
            pin.title = pinTitle;
            pin.disabled = pinDisabled;
            head.setAttribute('aria-checked', choice === 'head' ? 'true' : 'false');
            pin.setAttribute('aria-checked', choice === 'pin' ? 'true' : 'false');
            wrap.classList.toggle('is-pin', choice === 'pin');
            wrap.classList.toggle('is-invalid', choice === 'pin' && row === null);
        }

        function renderManualTcRows() {
            const box = document.getElementById('manualTcRows');
            if (!box) return;
            const show = !isOfficialSource() && commitMode === 'manual' && isTcBranchSectionVisible() && tcSource !== 'commit';
            const builds = show ? currentEngineBuilds().filter(b => TC_HEX.test(b.key)) : [];
            box.style.display = builds.length > 0 ? 'block' : 'none';
            const existing = new Map(Array.from(box.querySelectorAll('.manual-tc-row')).map(r => [r.dataset.sha, r]));
            box.innerHTML = '';
            builds.forEach((b) => {
                let row = existing.get(b.key);
                if (!row) {
                    row = document.createElement('div');
                    row.className = 'commit-item selected manual-tc-row';
                    row.dataset.sha = b.key;
                    const info = document.createElement('div');
                    info.className = 'commit-info';
                    const sha = document.createElement('div');
                    sha.className = 'commit-sha';
                    const link = document.createElement('a');
                    link.href = b.href;
                    link.target = '_blank';
                    link.rel = 'noopener noreferrer';
                    link.textContent = b.label;
                    link.title = b.key;
                    sha.appendChild(link);
                    const msg = document.createElement('div');
                    msg.className = 'commit-message';
                    info.appendChild(sha);
                    info.appendChild(msg);
                    row.appendChild(info);
                    row.appendChild(createTcToggle(b.key));
                }
                const msg = row.querySelector('.commit-message');
                if (msg) msg.textContent = b.sub || '';
                box.appendChild(row);
            });
        }

        function tcMapModel() {
            const branch = currentTcBranch();
            const explicit = ((document.getElementById('tcCommitInput') || {}).value || '').trim().toLowerCase();
            const builds = currentEngineBuilds().map((b) => {
                const choice = tcChoiceFor(b.key);
                const out = { key: b.key, label: b.label, sub: b.sub, href: b.href, source: choice, tc: null };
                if (choice === 'head') {
                    out.tc = tcInfo.head;
                    if (!out.tc) {
                        out.pending = true;
                        out.problem = tcInfo.headError || `reading the head of ${branch}…`;
                    }
                } else if (choice === 'commit') {
                    if (TC_HEX.test(explicit)) out.tc = explicit;
                    else out.problem = 'enter a testcase commit';
                } else if (b.pr) {
                    out.pending = true;
                    out.problem = 'the merge-base\'s pin row, read when the request starts';
                } else {
                    const row = rowOf(b.key);
                    if (row === undefined) {
                        out.pending = true;
                        out.problem = tcInfo.error || 'reading the TC pin table…';
                    } else if (row === null) {
                        out.problem = `no TC pin row (table starts ${developTableStart()})`;
                    } else if (row.error || !row.tc) {
                        out.problem = row.error || 'pin row has no commit for this repository';
                    } else {
                        out.tc = row.tc;
                        out.pin = { build: row.build, state: row.state };
                    }
                }
                return out;
            });
            return { repo: tcInfo.repo || TC_REPOS[getSelectedTestType()].repo, branch, builds };
        }

        function updateTcVersionNote() {
            const note = document.getElementById('tcVersionNote');
            const pinRadio = document.getElementById('tcSourcePin');
            const commitInput = document.getElementById('tcCommitInput');
            const branch = currentTcBranch();
            const pinsApply = pinsApplyToBranch(branch);
            if (pinRadio) {
                pinRadio.disabled = !pinsApply;
                const seg = pinRadio.closest('.segment');
                if (seg) seg.title = pinsApply ? 'Each build\'s own row of the TC pin table'
                    : `TC pins are for the develop and feature/* testcase branches; this request takes ${branch}`;
            }
            if (!pinsApply && (tcSource === 'pin' || Array.from(tcChoiceByCommit.values()).includes('pin'))) {
                setTcSource('head');
                return;
            }
            if (commitInput) commitInput.style.display = tcSource === 'commit' ? 'block' : 'none';
            if (!note) return;
            note.innerHTML = '';
            const builds = currentEngineBuilds();
            const choices = builds.map(b => tcChoiceFor(b.key));
            const head = tcInfo.head ? tcInfo.head.substring(0, 10) : null;
            const add = (text, cls) => {
                const span = document.createElement('span');
                if (cls) span.className = cls;
                span.textContent = text;
                note.appendChild(span);
                return span;
            };
            if (tcSource === 'commit') {
                const v = ((commitInput && commitInput.value) || '').trim().toLowerCase();
                add(TC_HEX.test(v) ? `Every build is tested with testcase commit ${v.substring(0, 10)}.`
                    : 'Every build is tested with the commit given here.', TC_HEX.test(v) || !v ? null : 'tc-note-warn');
                return;
            }
            const pins = choices.filter(c => c === 'pin').length;
            if (pins === 0) {
                add(head ? `Every build is tested with ${branch} at ${head}, read again when the request starts.`
                    : (tcInfo.headError || `Every build is tested with the head of ${branch}.`));
            } else if (pins === choices.length && choices.length > 0) {
                add('Each build is tested with its own TC pin row, as gha-ci and daily regression test that engine commit.');
            } else if (choices.length > 0) {
                add(`Mixed: ${pins} build${pins === 1 ? '' : 's'} on ${pins === 1 ? 'its' : 'their'} TC pin, `
                    + `${choices.length - pins} on the ${branch} head${head ? ` (${head})` : ''}.`);
            } else {
                add(tcSource === 'pin' ? 'Each selected build will take its own TC pin row.'
                    : `Every build is tested with the head of ${branch}.`);
            }
            if (builds.some(b => b.pr) && tcSource === 'pin') {
                add(' A PR takes the pin row of its merge-base with the CUBRID branch.');
            }
            const noRow = builds.filter(b => !b.pr && tcChoiceFor(b.key) === 'pin' && rowOf(b.key) === null);
            if (noRow.length > 0) {
                const warn = add(` ${noRow.length} of them ${noRow.length === 1 ? 'has' : 'have'} no TC pin row `
                    + `(the develop table starts at ${developTableStart()}). `, 'tc-note-warn');
                const btn = document.createElement('button');
                btn.type = 'button';
                btn.className = 'link-btn';
                btn.textContent = `Keep ${noRow.length === 1 ? 'it' : 'them'} on the branch head`;
                btn.addEventListener('click', keepNoRowBuildsOnHead);
                warn.appendChild(btn);
            }
            if (tcInfo.error && pins > 0) add(` ${tcInfo.error}`, 'tc-note-warn');
        }

        function refreshTcView() {
            const visible = isTcBranchSectionVisible();
            document.body.classList.toggle('tc-versions-on', visible && tcSource !== 'commit');
            document.querySelectorAll('.tc-toggle').forEach(updateTcToggle);
            updateTcVersionNote();
            renderManualTcRows();
            const panel = document.getElementById('tcMapPanel');
            if (!panel) return;
            const builds = visible ? currentEngineBuilds() : [];
            if (!visible || builds.length === 0) {
                panel.style.display = 'none';
                return;
            }
            panel.style.display = 'block';
            if (window.TcMap) {
                window.TcMap.render(panel, tcMapModel(), {
                    title: 'Testcase version per build',
                    buildsLabel: isOfficialSource() ? 'Official builds' : (commitMode === 'pr' ? 'Pull request' : 'Engine commits')
                });
            }
        }

        // The request fields: nothing for the default (every build on the branch head)
        function tcRequestFields() {
            if (!isTcBranchSectionVisible()) return {};
            const branch = currentTcBranch();
            if (tcSource === 'commit') {
                const v = ((document.getElementById('tcCommitInput') || {}).value || '').trim().toLowerCase();
                if (!TC_HEX.test(v)) throw new Error('Enter the testcase commit to test with (7 to 40 hex)');
                return { tcSource: 'commit', tcCommit: v };
            }
            const builds = currentEngineBuilds();
            if (builds.some(b => b.pr)) {
                if (tcSource === 'pin' && !pinsApplyToBranch(branch)) throw new Error(`TC pins are for the develop and feature/* testcase branches, not ${branch}`);
                return tcSource === 'pin' ? { tcSource: 'pin' } : {};
            }
            const chosen = builds.filter(b => TC_HEX.test(b.key)).map(b => [b.key, tcChoiceFor(b.key)]);
            const pins = chosen.filter(([, c]) => c === 'pin');
            if (pins.length === 0) return {};
            if (!pinsApplyToBranch(branch)) throw new Error(`TC pins are for the develop and feature/* testcase branches, not ${branch}`);
            const noRow = pins.filter(([k]) => rowOf(k) === null).map(([k]) => k.substring(0, 10));
            if (noRow.length > 0) {
                throw new Error(`No TC pin row for ${noRow.join(', ')} (the develop table starts at ${developTableStart()}). `
                    + 'Switch them to the branch head, or test with a commit.');
            }
            if (pins.length === chosen.length && chosen.length === builds.length) return { tcSource: 'pin' };
            const byCommit = {};
            pins.forEach(([k]) => { byCommit[k] = 'pin'; });
            return { tcSource: 'head', tcSourceByCommit: byCommit };
        }

        function setupTcVersionControls() {
            document.querySelectorAll('input[name="tcSource"]').forEach((radio) => {
                radio.addEventListener('change', () => {
                    if (radio.checked) setTcSource(radio.value);
                });
            });
            const commitInput = document.getElementById('tcCommitInput');
            if (commitInput) commitInput.addEventListener('input', refreshTcView);
            const branchInput = document.getElementById('tcBranchInput');
            if (branchInput) branchInput.addEventListener('input', () => scheduleTcInfo(400));
            const manual = document.getElementById('manualCommitInput');
            if (manual) manual.addEventListener('input', () => scheduleTcInfo(400));
            const pr = document.getElementById('prNumberInput');
            if (pr) pr.addEventListener('input', refreshTcView);
        }
        document.addEventListener('DOMContentLoaded', setupTcVersionControls);
