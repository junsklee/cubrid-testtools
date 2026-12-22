/**
 * Report Client-Side JavaScript
 */

// Ensure execution whether this script is injected after DOMContentLoaded or before
(function initReportRendering() {
    function getData() {
        return (typeof reportData !== 'undefined') ? reportData :
               (typeof resultsData !== 'undefined') ? resultsData : null;
    }
    async function render() {
        var data = getData();
        if (data) await processReportData(data);
    }
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', render);
    } else {
        // DOM already ready
        render();
    }
})();

/**
 * Process and display report data
 */
async function processReportData(data) {
    // Prefer modern container id used by current report template
    const container = document.getElementById('report-content') || document.getElementById('resultsContainer');
    if (!container) return;

    // Show loading state
    container.innerHTML = '<div style="text-align: center; padding: 2rem; color: var(--text-secondary);">Processing report data...</div>';

    try {
        // Normalize payload (now async to sort commits)
        const normalized = await normalizePayload(data);

        // Check if build-only mode
        const buildOnlyMode = data.buildOnlyMode || data.buildOnly || false;

        // Create statistics grid
        const stats = calculateStatistics(normalized);
        const statsHtml = createStatisticsGrid(stats, buildOnlyMode);

        // Create results table
        const tableHtml = createResultsTable(normalized, buildOnlyMode);

        container.innerHTML = statsHtml + tableHtml;

        // Add event listeners
        attachEventListeners();

        // Wire toolbar buttons if present
        wireToolbar(normalized);
        
    } catch (error) {
        console.error('Error processing report data:', error);
        container.innerHTML = `
            <div style="text-align: center; padding: 2rem; color: var(--error);">
                Failed to process report data: ${error.message}
            </div>
        `;
    }
}

// Normalize payload to expected shape: { commits: string[], results: { [test]: { [commit]: result } } }
async function normalizePayload(data) {
    // If already in expected map shape, check if we need to sort commits
    if (data && !Array.isArray(data.results)) {
        // Sort existing commits if not already sorted chronologically
        if (data.commits && data.commits.length > 1) {
            data.commits = await sortCommitsChronologically(data.commits);
        }
        return data;
    }

    const resultsArray = Array.isArray(data && data.results) ? data.results : [];
    const commitsSet = new Set();
    const resultsMap = {};

    resultsArray.forEach(item => {
        const testName = item.test || 'unknown_test';
        const commit = item.commit || 'unknown_commit';
        commitsSet.add(commit);
        if (!resultsMap[testName]) resultsMap[testName] = {};
        // An upload result follows the build result of the same commit; it must not replace it
        // (last-write-wins showed a successful build as "upload_failed").
        const existing = resultsMap[testName][commit];
        const status = (item.status || '').toString();
        if (existing && /^build_/.test(existing.status) && /^upload_/.test(status)) {
            existing.uploadStatus = status;
            return;
        }
        resultsMap[testName][commit] = {
            status: item.status || 'unknown',
            message: item.message || '',
            attempts: item.attempts || 0,
            flaky: !!item.flaky,
            passWithoutOk: !!item.passWithoutOk,
            logPath: item.logPath || ''
        };
    });

    // Sort commits chronologically (oldest to newest)
    const sortedCommits = await sortCommitsChronologically(Array.from(commitsSet));

    return {
        commits: sortedCommits,
        results: resultsMap
    };
}

// Sort commits chronologically from oldest to newest
async function sortCommitsChronologically(commits) {
    if (!commits || commits.length <= 1) return commits;
    
    try {
        // Try to fetch commit details from GitHub API for proper chronological sorting
        const commitDetails = await Promise.all(
            commits.map(async (sha) => {
                try {
                    const response = await fetch(`/api/github/commit/${sha}`);
                    if (response.ok) {
                        const commitData = await response.json();
                        return {
                            sha: sha,
                            timestamp: new Date(commitData.commit.author.date).getTime()
                        };
                    }
                } catch (error) {
                    console.warn(`Failed to fetch commit details for ${sha}:`, error);
                }
                
                // Fallback: use commit SHA for lexicographical ordering
                return {
                    sha: sha,
                    timestamp: null
                };
            })
        );
        
        // Sort by timestamp (oldest first), fall back to SHA comparison for equal/null timestamps
        commitDetails.sort((a, b) => {
            if (a.timestamp && b.timestamp) {
                return a.timestamp - b.timestamp; // Oldest first
            } else if (a.timestamp && !b.timestamp) {
                return -1; // Timestamped commits come first
            } else if (!a.timestamp && b.timestamp) {
                return 1;
            } else {
                // Both have no timestamp, use lexicographical order
                return a.sha.localeCompare(b.sha);
            }
        });
        
        return commitDetails.map(item => item.sha);
        
    } catch (error) {
        console.warn('Failed to sort commits chronologically, using lexicographical order:', error);
        // Fallback to simple lexicographical sort
        return commits.slice().sort();
    }
}

/**
 * Calculate statistics from results
 */function calculateStatistics(data) {
    let totalTests = 0;
    let passedTests = 0;
    let failedTests = 0;
    let errorTests = 0;
    let flakyTests = 0;
    let uploadFailures = 0;

    // Process test results
    if (data.results) {
        for (const testName in data.results) {
            totalTests++;
            const testResults = data.results[testName];
            
            let hasPass = false;
            let hasFail = false;
            let hasError = false;
            let hasUploadFailure = false;
            
            for (const commit in testResults) {
                const result = testResults[commit];
                const status = result.status || '';

                // Handle both test statuses and build-only statuses.
                // Uploading the artifact is a stage after the build, so a failed
                // transfer is not a failed build and must not be counted here -
                // doing so reported successful builds as failures.
                if (status === 'pass' || status === 'build_success') hasPass = true;
                if (status === 'fail' || status === 'build_failed') hasFail = true;
                if (status === 'upload_failed') hasUploadFailure = true;
                if (status === 'error') hasError = true;
                if (result.flaky) flakyTests++;
            }
            
            if (hasError) errorTests++;
            else if (hasPass && !hasFail) { passedTests++; if (hasUploadFailure) uploadFailures++; }
            else failedTests++;
        }
    }
    
    return {
        total: totalTests,
        passed: passedTests,
        failed: failedTests,
        error: errorTests,
        flaky: flakyTests,
        uploadFailures: uploadFailures,
        passRate: totalTests > 0 ? Math.round((passedTests / totalTests) * 100) : 0
    };
}

/**
 * Create statistics grid HTML
 */
function createStatisticsGrid(stats, buildOnlyMode = false) {
    if (buildOnlyMode) {
        return `
            <div class="stats-grid">
                <div class="stat-card">
                    <div class="stat-value" style="color: var(--success-color)">${stats.total}</div>
                    <div class="stat-label">Builds Completed</div>
                </div>
                <div class="stat-card">
                    <div class="stat-value" style="color: var(--success-color)">${stats.passed}</div>
                    <div class="stat-label">Successful</div>
                </div>
                <div class="stat-card">
                    <div class="stat-value" style="color: var(--error-color)">${stats.failed}</div>
                    <div class="stat-label">Failed</div>
                </div>
                <div class="stat-card">
                    <div class="stat-value">${stats.passRate}%</div>
                    <div class="stat-label">Success Rate</div>
                </div>
            </div>
            <div style="background: rgba(59, 130, 246, 0.1); border-left: 4px solid var(--primary); padding: 1rem; margin: 1rem 0; border-radius: 4px;">
                <strong>Build-Only Mode:</strong> This report shows build results only. No tests were executed.
            </div>
        `;
    }

    return `
        <div class="stats-grid">
            <div class="stat-card">
                <div class="stat-value">${stats.total}</div>
                <div class="stat-label">Total Tests</div>
            </div>
            <div class="stat-card">
                <div class="stat-value" style="color: var(--success-color)">${stats.passed}</div>
                <div class="stat-label">Passed</div>
            </div>
            <div class="stat-card">
                <div class="stat-value" style="color: var(--error-color)">${stats.failed}</div>
                <div class="stat-label">Failed</div>
            </div>
            <div class="stat-card">
                <div class="stat-value">${stats.passRate}%</div>
                <div class="stat-label">Pass Rate</div>
            </div>
        </div>
    `;
}

/**
 * Create results table HTML
 */
function createResultsTable(data, buildOnlyMode = false) {
    if (!data.results || Object.keys(data.results).length === 0) {
        return '<p>No test results available</p>';
    }

    const commits = data.commits || [];
    const tests = Object.keys(data.results);

    let html = '<div class="results-table"><table class="results">';
    // Add colgroup to enforce first column width under table-layout: fixed
    html += '<colgroup><col class="col-test">';
    commits.forEach(() => { html += '<col>'; });
    html += '<col></colgroup>';

    // Header - adjust labels for build-only mode
    const firstColumnLabel = buildOnlyMode ? 'Build Target' : 'Test Case';
    const verdictLabel = buildOnlyMode ? 'Build Status' : 'Verdict';
    html += `<thead><tr><th>${firstColumnLabel}</th>`;
    commits.forEach(commit => {
        html += `<th title="${commit}">${commit.substring(0, 7)}</th>`;
    });
    html += `<th>${verdictLabel}</th></tr></thead>`;
    
    // Body
    html += '<tbody>';
    tests.forEach(test => {
        html += `<tr><td class="test-name" data-test="${test}">${test}</td>`;
        
        commits.forEach(commit => {
            const result = data.results[test][commit];
            if (result) {
                const statusClass = `result-${result.status}`;
                const statusText = result.status.toUpperCase() + (result.passWithoutOk ? '*' : '');
                const attempts = result.attempts ? `(${result.attempts})` : '';
                const logLink = result.logPath ? `<br><a href="/api/log-root/${encodeURIComponent(getRequestId())}/${encodeURIComponent(result.logPath.split('/').pop())}" target="_blank" class="log-link">view log</a>` : '';
                html += `<td><span class="${statusClass}">${statusText}${attempts}</span>${logLink}</td>`;
            } else {
                html += '<td>-</td>';
            }
        });
        
        // Add verdict
        const verdict = determineVerdict(data.results[test], commits);
        html += `<td class="${verdict.class}">${verdict.text}</td>`;
        html += '</tr>';
    });
    html += '</tbody></table></div>';
    
    return html;
}

function getRequestId() {
    try {
        if (typeof reportData !== 'undefined' && reportData.requestId) return reportData.requestId;
        if (typeof resultsData !== 'undefined' && resultsData.requestId) return resultsData.requestId;
    } catch (e) {}
    // Fallback: parse from URL param `id`
    try {
        const params = new URLSearchParams(window.location.search);
        return params.get('id') || '';
    } catch (e) { return ''; }
}

/**
 * Determine test verdict
 */
function determineVerdict(testResults, commits) {
    // Simplified verdict logic
    let failCount = 0;
    let hasFlaky = false;
    
    for (const commit of commits) {
        const result = testResults[commit];
        if (result) {
            if (result.flaky) hasFlaky = true;
            if (result.status === 'fail') failCount++;
        }
    }
    
    if (hasFlaky) {
        return { text: 'Flaky', class: 'verdict-flaky' };
    }
    if (failCount === 0) {
        return { text: 'Pass', class: 'verdict-success' };
    }
    if (failCount === commits.length) {
        return { text: 'Pre-existing', class: 'verdict-preexisting' };
    }
    return { text: 'Unstable', class: 'verdict-unstable' };
}

/**
 * Attach event listeners
 */
function attachEventListeners() {
    // Add click handlers for test names
    document.querySelectorAll('.test-name').forEach(el => {
        el.addEventListener('click', function() {
            const testName = this.getAttribute('data-test');
            showTestDetails(testName);
        });
    });
}

function wireToolbar(data) {
    const reqId = getRequestId();
    const btnBuilder = document.getElementById('btnBuilderLog');
    const btnTester = document.getElementById('btnTesterLog');
    const btnJson = document.getElementById('btnDownloadJson');
    const btnCsv = document.getElementById('btnDownloadCsv');
    const modal = document.getElementById('log-modal');
    const modalTitle = document.getElementById('log-modal-title');
    const modalBody = document.getElementById('log-modal-body');
    const modalClose = document.getElementById('log-modal-close');

    function openModal(title, content) {
        modalTitle.textContent = title;
        modalBody.textContent = content || '';
        modal.classList.add('show');
    }
    function closeModal() { modal.classList.remove('show'); }
    if (modalClose) modalClose.addEventListener('click', closeModal);
    if (modal) modal.addEventListener('click', (e) => { if (e.target === modal) closeModal(); });

    if (btnBuilder) {
        btnBuilder.addEventListener('click', async () => {
            try {
                const res = await fetch(`/api/log-root/${encodeURIComponent(reqId)}/builder.log`);
                const text = await res.text();
                openModal('Builder Log', text);
            } catch (e) { openModal('Builder Log', 'Failed to load log'); }
        });
    }
    if (btnTester) {
        btnTester.addEventListener('click', async () => {
            try {
                const res = await fetch(`/api/log-root/${encodeURIComponent(reqId)}/tester.log`);
                const text = await res.text();
                openModal('Tester Log', text);
            } catch (e) { openModal('Tester Log', 'Failed to load log'); }
        });
    }
    if (btnJson) {
        btnJson.addEventListener('click', () => {
            const blob = new Blob([JSON.stringify((typeof reportData !== 'undefined' ? reportData : data), null, 2)], { type: 'application/json' });
            const url = URL.createObjectURL(blob);
            const a = document.createElement('a');
            a.href = url; a.download = `${reqId || 'results'}.json`; a.click();
            URL.revokeObjectURL(url);
        });
    }
    if (btnCsv) {
        btnCsv.addEventListener('click', () => {
            const csv = toCsv(data);
            const blob = new Blob([csv], { type: 'text/csv' });
            const url = URL.createObjectURL(blob);
            const a = document.createElement('a');
            a.href = url; a.download = `${reqId || 'results'}.csv`; a.click();
            URL.revokeObjectURL(url);
        });
    }
}

function toCsv(data) {
    const commits = data.commits || [];
    const tests = Object.keys(data.results || {});
    const header = ['Test', ...commits.map(c => c.substring(0,7)), 'Verdict'];
    const lines = [header.join(',')];
    tests.forEach(test => {
        const row = [JSON.stringify(test)];
        commits.forEach(commit => {
            const result = (data.results[test] || {})[commit];
            row.push(result ? result.status.toUpperCase() : '');
        });
        const verdict = determineVerdict(data.results[test], commits).text;
        row.push(verdict);
        lines.push(row.join(','));
    });
    return lines.join('\n');
}

/**
 * Show test details modal
 */
function showTestDetails(testName) {
    console.log('Show details for test:', testName);
    // Implementation for showing test details modal
}