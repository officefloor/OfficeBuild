// Reports how far the application's black box tests have got, for
// OfficeAssistant to show as one bar as they run. They are counted together,
// whatever they test, as Playwright knows how many there are from the start.
// OfficeBuild names it in PW_TEST_REPORTER, beside the reporters the tests
// configure, and gives the file to write in OFFICEBUILD_BLACK_BOX_PROGRESS and the
// run in OFFICEBUILD_TEST_RUN. Given OFFICEBUILD_STOP_AT_FAILURE, it stops the
// tests once one fails, as when they run against the code from before the change,
// where one failing already shows they notice it.
'use strict';

const fs = require('fs');

class TestProgressReporter {
	constructor() {
		this.file = process.env.OFFICEBUILD_BLACK_BOX_PROGRESS;
		this.run = process.env.OFFICEBUILD_TEST_RUN || '';
		this.stopAtFailure = process.env.OFFICEBUILD_STOP_AT_FAILURE === 'true';
		this.stopping = false;
		this.total = 0;
		// The last result of each test, as a test retried ends more than once
		this.results = new Map();
	}

	printsToStdio() {
		return false;
	}

	onBegin(config, suite) {
		this.total = suite.allTests().length;
		this.write('running');
	}

	onTestEnd(test, result) {
		if (this.stopping) {
			// Cut short as the tests were stopped, so says nothing
			return;
		}
		this.results.set(test.id, result.status);
		this.write('running');
		const failed = result.status !== 'skipped' && result.status !== test.expectedStatus;
		if (this.stopAtFailure && failed && result.retry >= test.retries) {
			// As a person pressing Ctrl and C, so Playwright closes its browser, then ends as not passed
			this.stopping = true;
			process.kill(process.pid, 'SIGINT');
		}
	}

	onEnd(result) {
		this.write(result.status === 'passed' ? 'passed' : 'failed');
	}

	write(state) {
		if (!this.file) {
			return;
		}
		let passed = 0;
		let failed = 0;
		let skipped = 0;
		for (const status of this.results.values()) {
			if (status === 'passed') {
				passed++;
			} else if (status === 'skipped') {
				skipped++;
			} else {
				failed++;
			}
		}
		const progress = { run: this.run, state, total: this.total, passed, failed, skipped };
		try {
			// Written whole, then moved in place, so it is never read half written
			const writing = this.file + '.' + process.pid;
			fs.writeFileSync(writing, JSON.stringify(progress));
			fs.renameSync(writing, this.file);
		} catch (error) {
			// Progress is only shown, so the tests carry on without it
		}
	}
}

module.exports = TestProgressReporter;
