/**
 * Builder Controller - Handles Builder proxy endpoints
 */

const proxyService = require('../services/proxyService');
const config = require('../config');

class BuilderController {
    /**
     * Submit build request to Builder
     */
    async submitBuild(req, res) {
        try {
            const builderUrl = `${config.builder.protocol}://${config.builder.host}:${config.builder.port}/build`;
            
            const result = await proxyService.requestJson(builderUrl, {
                method: 'POST',
                headers: {
                    'Content-Type': 'application/json'
                },
                body: JSON.stringify(req.body)
            });
            
            res.status(result.statusCode).json(result.json);
        } catch (err) {
            console.error('Error submitting build:', err);
            res.status(500).json({ error: err.message });
        }
    }

    /**
     * Submit PR build request to Builder (accepts { prNumber, tests, ... })
     */
    async submitPrBuild(req, res) {
        try {
            const builderUrl = `${config.builder.protocol}://${config.builder.host}:${config.builder.port}/build`;

            // Construct body ensuring prNumber is an integer or numeric string
            const body = { ...req.body };
            if (!('prNumber' in body)) {
                return res.status(400).json({ error: 'Missing prNumber' });
            }
            // Ensure commits array is omitted to avoid ambiguity
            if ('commits' in body && Array.isArray(body.commits) && body.commits.length > 0) {
                delete body.commits;
            }

            const result = await proxyService.requestJson(builderUrl, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(body)
            });
            res.status(result.statusCode).json(result.json);
        } catch (err) {
            console.error('Error submitting PR build:', err);
            res.status(500).json({ error: err.message });
        }
    }

    /**
     * The testcase branch head and each engine commit's TC pin row (Builder GET /tc-pins)
     */
    async getTcPins(req, res) {
        try {
            const params = new URLSearchParams();
            const testType = req.query.testType === 'sql' ? 'sql' : 'shell';
            params.set('testType', testType);
            if (typeof req.query.branch === 'string' && req.query.branch.trim()) {
                params.set('branch', req.query.branch.trim());
            }
            if (typeof req.query.commits === 'string') {
                const commits = req.query.commits.split(',')
                    .map(c => c.trim().toLowerCase())
                    .filter(c => /^[0-9a-f]{7,40}$/.test(c))
                    .slice(0, 200);
                params.set('commits', commits.join(','));
            }
            const builderUrl = `${config.builder.protocol}://${config.builder.host}:${config.builder.port}/tc-pins?${params.toString()}`;
            const result = await proxyService.requestJson(builderUrl);
            res.status(result.statusCode).json(result.json);
        } catch (err) {
            console.error('Error reading TC pins:', err);
            res.status(502).json({ error: err.message });
        }
    }

    /**
     * Get build status from Builder
     */
    async getBuildStatus(req, res) {
        try {
            const { taskId } = req.query;
            
            // Build URL with optional taskId parameter
            let builderUrl = `${config.builder.protocol}://${config.builder.host}:${config.builder.port}/status`;
            if (taskId) {
                builderUrl += `?taskId=${taskId}`;
            }
            
            const result = await proxyService.requestJson(builderUrl);
            res.status(result.statusCode).json(result.json);
        } catch (err) {
            console.error('Error getting build status:', err);
            res.status(500).json({ error: err.message });
        }
    }

    /**
     * Remove a build request from queue or cancel a running request
     */
    async removeFromQueue(req, res) {
        try {
            const taskId = req.body && req.body.taskId ? String(req.body.taskId).trim() : '';
            if (!taskId) {
                return res.status(400).json({ error: 'Missing taskId' });
            }

            const builderUrl = `${config.builder.protocol}://${config.builder.host}:${config.builder.port}/queue/remove`;
            // The Builder logs who removed or cancelled a request and reports it in /status
            const peer = req.socket && req.socket.remoteAddress ? req.socket.remoteAddress.replace(/^::ffff:/, '') : '';
            const forwarded = req.headers['x-forwarded-for'];
            const headers = { 'Content-Type': 'application/json' };
            if (forwarded || peer) {
                headers['X-Forwarded-For'] = forwarded ? `${forwarded}, ${peer}` : peer;
            }
            if (req.headers['user-agent']) {
                headers['User-Agent'] = req.headers['user-agent'];
            }
            const result = await proxyService.requestJson(builderUrl, {
                method: 'POST',
                headers,
                body: JSON.stringify({ taskId })
            });

            res.status(result.statusCode).json(result.json);
        } catch (err) {
            console.error('Error removing build request:', err);
            res.status(500).json({ error: err.message });
        }
    }

    /**
     * Get Builder health status
     */
    async getHealth(req, res) {
        try {
            const builderUrl = `${config.builder.protocol}://${config.builder.host}:${config.builder.port}/health`;
            
            const result = await proxyService.requestJson(builderUrl);
            res.status(result.statusCode).json(result.json);
        } catch (err) {
            console.error('Error getting builder health:', err);
            res.status(500).json({ error: err.message });
        }
    }

}

module.exports = new BuilderController();
