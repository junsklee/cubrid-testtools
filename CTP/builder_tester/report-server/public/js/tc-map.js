/*
 * Engine build -> testcase commit map, shared by the dashboard (before a request is sent) and the
 * report (what the request ran). Builds on the left, the testcase commits they are tested with on
 * the right, one connector per build: one branch head for every build reads n:1, each build on its
 * own TC pin n:n, and anything between n:m.
 *
 *   TcMap.render(container, {
 *     repo: 'cubrid-testcases-private-ex', branch: 'develop',
 *     builds: [{ key, label, sub, href, source: 'head'|'pin'|'commit', tc: '<sha>'|null,
 *                pin: { build, state }, problem: 'text' }]
 *   })
 *
 * A build whose testcase commit is not known (tc null) is drawn to a dashed "unresolved" card
 * carrying its problem text.
 */
(function (global) {
    'use strict';

    const STYLE_ID = 'tc-map-style';
    const SOURCE_META = {
        head: { label: 'Branch head', short: 'head', color: '#3C5A78' },
        pin: { label: 'TC pin', short: 'pin', color: '#2E7D6B' },
        commit: { label: 'Commit', short: 'commit', color: '#9A6B1F' },
        none: { label: 'Unresolved', short: '?', color: '#B4483E' }
    };

    const CSS = `
.tcmap { --tcm-ink: #1C2430; --tcm-muted: #5B6675; --tcm-line: #E8DFCE; --tcm-card: #FFFFFF;
  --tcm-sunken: #F7F3EA; font-family: 'Pretendard','Inter',-apple-system,'Noto Sans KR',sans-serif;
  color: var(--tcm-ink); }
.tcmap-head { display: flex; align-items: center; justify-content: space-between; gap: .75rem;
  flex-wrap: wrap; margin-bottom: .625rem; }
.tcmap-title { font-size: .75rem; font-weight: 700; letter-spacing: .06em; text-transform: uppercase;
  color: var(--tcm-muted); }
.tcmap-summary { display: inline-flex; align-items: center; gap: .5rem; font-size: .8125rem; color: var(--tcm-muted); }
.tcmap-ratio { font-family: 'JetBrains Mono','D2Coding',Consolas,monospace; font-weight: 700; font-size: .75rem;
  padding: .125rem .5rem; border-radius: 999px; background: #E7EBF1; color: #2C4560; }
.tcmap-legend { display: flex; gap: .875rem; flex-wrap: wrap; margin-top: .625rem; font-size: .75rem; color: var(--tcm-muted); }
.tcmap-legend span { display: inline-flex; align-items: center; gap: .375rem; }
.tcmap-legend i { width: 18px; height: 0; border-top: 2px solid currentColor; display: inline-block; }
.tcmap-legend i.dashed { border-top-style: dashed; }
.tcmap-stage { position: relative; display: grid; grid-template-columns: minmax(0, 1fr) clamp(48px, 14%, 120px) minmax(0, 1fr);
  align-items: start; padding: .75rem; background: var(--tcm-sunken); border: 1px solid var(--tcm-line); border-radius: 10px; }
.tcmap-col { display: flex; flex-direction: column; gap: .5rem; min-width: 0; position: relative; z-index: 1; }
.tcmap-col-label { font-size: .6875rem; font-weight: 600; letter-spacing: .05em; text-transform: uppercase;
  color: var(--tcm-muted); margin: 0 0 .125rem .125rem; }
.tcmap-col.tcs { align-self: stretch; }
.tcmap-col.tcs > .tcmap-col-label + .tcmap-card { margin-top: auto; }
.tcmap-col.tcs > .tcmap-card:last-child { margin-bottom: auto; }
.tcmap-svg { position: absolute; inset: 0; width: 100%; height: 100%; pointer-events: none; overflow: visible; z-index: 0; }
.tcmap-card { position: relative; background: var(--tcm-card); border: 1px solid var(--tcm-line); border-radius: 8px;
  padding: .4375rem .625rem; min-width: 0; box-shadow: 0 1px 2px rgba(28,36,48,.05); }
.tcmap-card.build { border-left: 3px solid var(--tcm-accent, #3C5A78); }
.tcmap-card.tc { border-right: 3px solid var(--tcm-accent, #3C5A78); }
.tcmap-card.tc.unresolved { border-style: dashed; border-right-style: solid; background: #FDF6F4; }
.tcmap-card.tc.pending { border-style: dashed; border-right-style: solid; background: #FBFAF6; }
.tcmap-card.tc.pending .tcmap-sha { color: var(--tcm-muted); font-weight: 600; }
.tcmap-row1 { display: flex; align-items: baseline; gap: .5rem; min-width: 0; }
.tcmap-sha { font-family: 'JetBrains Mono','D2Coding',Consolas,monospace; font-size: .8125rem; font-weight: 700;
  color: #2C4560; text-decoration: none; white-space: nowrap; }
a.tcmap-sha:hover { text-decoration: underline; }
.tcmap-tag { font-size: .6875rem; font-weight: 600; padding: .0625rem .4375rem; border-radius: 999px;
  white-space: nowrap; color: #fff; background: var(--tcm-accent, #3C5A78); }
.tcmap-count { margin-left: auto; font-size: .6875rem; color: var(--tcm-muted); white-space: nowrap; }
.tcmap-sub { font-size: .75rem; color: var(--tcm-muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; margin-top: .0625rem; }
.tcmap-empty { padding: .875rem; text-align: center; font-size: .8125rem; color: var(--tcm-muted);
  border: 1px dashed var(--tcm-line); border-radius: 10px; }
.tcmap-dot { position: absolute; top: 50%; width: 9px; height: 9px; margin-top: -4.5px; border-radius: 50%;
  background: var(--tcm-card); border: 2px solid var(--tcm-accent, #3C5A78); }
.tcmap-card.build .tcmap-dot { right: -6px; }
.tcmap-card.tc .tcmap-dot { left: -6px; }
.tcmap path.tcmap-link { fill: none; stroke-width: 2; stroke-linecap: round; transition: stroke-width .15s ease, opacity .15s ease; }
.tcmap.hovering path.tcmap-link { opacity: .25; }
.tcmap.hovering path.tcmap-link.on { opacity: 1; stroke-width: 3; }
.tcmap.hovering .tcmap-card { opacity: .55; }
.tcmap.hovering .tcmap-card.on { opacity: 1; }
`;

    function ensureStyle(doc) {
        if (doc.getElementById(STYLE_ID)) return;
        const style = doc.createElement('style');
        style.id = STYLE_ID;
        style.textContent = CSS;
        doc.head.appendChild(style);
    }

    function el(doc, tag, cls, text) {
        const e = doc.createElement(tag);
        if (cls) e.className = cls;
        if (text != null) e.textContent = text;
        return e;
    }

    function shortSha(sha) {
        return typeof sha === 'string' ? sha.substring(0, 10) : '';
    }

    /** n:1, n:n, n:m or 1:1 for b builds on t testcase commits. */
    function ratioOf(b, t) {
        if (b === 0) return '';
        if (b === 1) return '1:1';
        if (t === 1) return 'n:1';
        if (t === b) return 'n:n';
        return 'n:m';
    }

    /** Groups builds by testcase commit; groups ordered by the mean position of their builds (fewer crossings). */
    function groupsOf(builds) {
        const groups = new Map();
        builds.forEach((b, i) => {
            const pending = !b.tc && !!b.pending;
            const key = b.tc ? `${b.tc}` : `${pending ? '~' + (b.source || 'head') : '?'}${b.problem || 'unresolved'}`;
            if (!groups.has(key)) {
                groups.set(key, { key, tc: b.tc || null, pending, problem: b.tc ? null : (b.problem || 'Not resolved'),
                    sources: new Set(), members: [], pins: [] });
            }
            const g = groups.get(key);
            g.sources.add(b.tc || pending ? (b.source || 'head') : 'none');
            g.members.push(i);
            if (b.pin && b.pin.build) g.pins.push(b.pin.build + (b.pin.state ? ` ${b.pin.state}` : ''));
        });
        return Array.from(groups.values())
            .map(g => Object.assign(g, { center: g.members.reduce((a, c) => a + c, 0) / g.members.length }))
            .sort((a, b) => a.center - b.center);
    }

    function sourceOfGroup(g) {
        if (g.sources.has('none')) return 'none';
        if (g.sources.size === 1) return Array.from(g.sources)[0];
        // One commit reached two ways (e.g. a pin that equals the head)
        return g.sources.has('pin') ? 'pin' : Array.from(g.sources)[0];
    }

    function render(container, model, options = {}) {
        if (!container) return;
        const doc = container.ownerDocument || document;
        ensureStyle(doc);
        if (container._tcMapObserver) {
            container._tcMapObserver.disconnect();
            container._tcMapObserver = null;
        }
        container.innerHTML = '';
        const builds = (model && Array.isArray(model.builds)) ? model.builds : [];
        const repo = (model && model.repo) || 'testcases';
        const root = el(doc, 'div', 'tcmap');
        container.appendChild(root);

        const head = el(doc, 'div', 'tcmap-head');
        head.appendChild(el(doc, 'div', 'tcmap-title', options.title || 'Testcase version per build'));
        const summary = el(doc, 'div', 'tcmap-summary');
        head.appendChild(summary);
        root.appendChild(head);

        if (builds.length === 0) {
            root.appendChild(el(doc, 'div', 'tcmap-empty', options.emptyText || 'Select commits to see which testcase commit each is tested with.'));
            return;
        }

        const groups = groupsOf(builds);
        const resolved = groups.filter(g => g.tc).length;
        const pendingCount = groups.filter(g => !g.tc && g.pending).length;
        const unresolved = groups.length - resolved - pendingCount;
        const ratio = ratioOf(builds.length, groups.length);
        summary.appendChild(el(doc, 'span', null,
            `${builds.length} build${builds.length === 1 ? '' : 's'} → ${resolved} testcase commit${resolved === 1 ? '' : 's'}`
            + (pendingCount ? ` (+${pendingCount} pending)` : '')
            + (unresolved ? ` (+${unresolved} unresolved)` : '')));
        if (ratio) summary.appendChild(el(doc, 'span', 'tcmap-ratio', ratio));

        const stage = el(doc, 'div', 'tcmap-stage');
        const left = el(doc, 'div', 'tcmap-col builds');
        const right = el(doc, 'div', 'tcmap-col tcs');
        const gutter = el(doc, 'div', 'tcmap-gutter');
        left.appendChild(el(doc, 'div', 'tcmap-col-label', options.buildsLabel || 'Engine builds'));
        right.appendChild(el(doc, 'div', 'tcmap-col-label', `${repo}${model.branch ? ' · ' + model.branch : ''}`));
        const svg = doc.createElementNS('http://www.w3.org/2000/svg', 'svg');
        svg.setAttribute('class', 'tcmap-svg');
        svg.setAttribute('aria-hidden', 'true');
        stage.appendChild(svg);
        stage.appendChild(left);
        stage.appendChild(gutter);
        stage.appendChild(right);
        root.appendChild(stage);

        const buildCards = builds.map((b, i) => {
            const source = b.tc || b.pending ? (b.source || 'head') : 'none';
            const meta = SOURCE_META[source] || SOURCE_META.head;
            const card = el(doc, 'div', 'tcmap-card build');
            card.style.setProperty('--tcm-accent', meta.color);
            card.dataset.index = String(i);
            const row = el(doc, 'div', 'tcmap-row1');
            const sha = el(doc, b.href ? 'a' : 'span', 'tcmap-sha', b.label || shortSha(b.key));
            if (b.href) {
                sha.href = b.href;
                sha.target = '_blank';
                sha.rel = 'noopener noreferrer';
            }
            sha.title = b.key || '';
            row.appendChild(sha);
            const tag = el(doc, 'span', 'tcmap-tag', meta.short);
            tag.title = meta.label;
            row.appendChild(tag);
            card.appendChild(row);
            if (b.sub) card.appendChild(el(doc, 'div', 'tcmap-sub', b.sub)).title = b.sub;
            card.appendChild(el(doc, 'span', 'tcmap-dot'));
            left.appendChild(card);
            return card;
        });

        const tcCards = groups.map((g) => {
            const source = sourceOfGroup(g);
            const meta = SOURCE_META[source];
            const card = el(doc, 'div', 'tcmap-card tc' + (g.tc ? '' : (g.pending ? ' pending' : ' unresolved')));
            card.style.setProperty('--tcm-accent', meta.color);
            const row = el(doc, 'div', 'tcmap-row1');
            if (g.tc) {
                const link = el(doc, 'a', 'tcmap-sha', shortSha(g.tc));
                link.href = `https://github.com/CUBRID/${repo}/commit/${g.tc}`;
                link.target = '_blank';
                link.rel = 'noopener noreferrer';
                link.title = g.tc;
                row.appendChild(link);
            } else {
                row.appendChild(el(doc, 'span', 'tcmap-sha', g.pending ? 'pending' : 'no commit'));
            }
            row.appendChild(el(doc, 'span', 'tcmap-tag', meta.label));
            row.appendChild(el(doc, 'span', 'tcmap-count', `×${g.members.length}`));
            card.appendChild(row);
            let sub;
            if (!g.tc) {
                sub = g.problem;
            } else if (source === 'pin') {
                const uniq = Array.from(new Set(g.pins));
                sub = uniq.length ? `pin row ${uniq.slice(0, 2).join(', ')}${uniq.length > 2 ? ` +${uniq.length - 2}` : ''}` : 'TC pin row';
            } else if (source === 'head') {
                sub = `head of ${model.branch || 'the branch'}`;
            } else {
                sub = 'given by hash';
            }
            const subEl = el(doc, 'div', 'tcmap-sub', sub);
            subEl.title = sub;
            card.appendChild(subEl);
            card.appendChild(el(doc, 'span', 'tcmap-dot'));
            right.appendChild(card);
            return card;
        });

        const legend = el(doc, 'div', 'tcmap-legend');
        const used = new Set(groups.map(sourceOfGroup));
        ['head', 'pin', 'commit', 'none'].forEach((s) => {
            if (!used.has(s)) return;
            const item = el(doc, 'span');
            item.style.color = SOURCE_META[s].color;
            item.appendChild(el(doc, 'i', s === 'none' ? 'dashed' : null));
            const label = el(doc, 'span', null, s === 'head' ? `${SOURCE_META[s].label} (one version for all)`
                : s === 'pin' ? `${SOURCE_META[s].label} (the build's own row)` : SOURCE_META[s].label);
            label.style.color = '#5B6675';
            item.appendChild(label);
            legend.appendChild(item);
        });
        root.appendChild(legend);

        const groupOfBuild = [];
        groups.forEach((g, gi) => g.members.forEach(m => { groupOfBuild[m] = gi; }));

        function draw() {
            while (svg.firstChild) svg.removeChild(svg.firstChild);
            const base = stage.getBoundingClientRect();
            if (!base.width) return;
            svg.setAttribute('viewBox', `0 0 ${base.width} ${base.height}`);
            buildCards.forEach((card, i) => {
                const target = tcCards[groupOfBuild[i]];
                const a = card.getBoundingClientRect();
                const b = target.getBoundingClientRect();
                const x1 = a.right - base.left + 1;
                const y1 = a.top + a.height / 2 - base.top;
                const x2 = b.left - base.left - 1;
                const y2 = b.top + b.height / 2 - base.top;
                const dx = Math.max(24, (x2 - x1) * 0.5);
                const path = doc.createElementNS('http://www.w3.org/2000/svg', 'path');
                path.setAttribute('d', `M${x1},${y1} C${x1 + dx},${y1} ${x2 - dx},${y2} ${x2},${y2}`);
                path.setAttribute('class', 'tcmap-link');
                const b0 = builds[i];
                const source = b0.tc || b0.pending ? (b0.source || 'head') : 'none';
                path.setAttribute('stroke', SOURCE_META[source].color);
                if (!b0.tc) path.setAttribute('stroke-dasharray', '5 4');
                path.dataset.build = String(i);
                path.dataset.group = String(groupOfBuild[i]);
                svg.appendChild(path);
            });
        }

        function highlight(buildIdx, groupIdx) {
            root.classList.add('hovering');
            svg.querySelectorAll('path').forEach((p) => {
                const on = buildIdx != null ? p.dataset.build === String(buildIdx) : p.dataset.group === String(groupIdx);
                p.classList.toggle('on', on);
            });
            buildCards.forEach((c, i) => c.classList.toggle('on',
                buildIdx != null ? i === buildIdx : groupOfBuild[i] === groupIdx));
            tcCards.forEach((c, gi) => c.classList.toggle('on',
                buildIdx != null ? gi === groupOfBuild[buildIdx] : gi === groupIdx));
        }
        function clear() {
            root.classList.remove('hovering');
            root.querySelectorAll('.on').forEach(n => n.classList.remove('on'));
        }
        buildCards.forEach((c, i) => {
            c.addEventListener('mouseenter', () => highlight(i, null));
            c.addEventListener('mouseleave', clear);
        });
        tcCards.forEach((c, gi) => {
            c.addEventListener('mouseenter', () => highlight(null, gi));
            c.addEventListener('mouseleave', clear);
        });

        draw();
        if (typeof ResizeObserver !== 'undefined') {
            const observer = new ResizeObserver(() => draw());
            observer.observe(stage);
            container._tcMapObserver = observer;
        }
        // Fonts or a parent that was hidden settle after the first layout
        setTimeout(draw, 60);
    }

    global.TcMap = { render, ratioOf, SOURCE_META };
})(typeof window !== 'undefined' ? window : this);
