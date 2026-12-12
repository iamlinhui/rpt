'use strict';
'require view';
'require fs';
'require poll';

function readLog() {
	return L.resolveDefault(fs.exec('/sbin/logread', ['-e', 'rpt-client']), {
		code: 0,
		stdout: '',
		stderr: ''
	});
}

return view.extend({
	load: function() {
		return readLog();
	},

	render: function(res) {
		var autoRefresh = true;
		var textarea = E('textarea', {
			id: 'rpt-syslog',
			readonly: 'readonly',
			rows: 25,
			style: 'width:100%;font-family:monospace;font-size:12px;box-sizing:border-box;white-space:pre;'
		});

		function applyLogResult(data) {
			var text = (data && data.stdout) ? data.stdout.trim() : '';
			textarea.value = text || _('No log entries found for rpt-client.');
			textarea.scrollTop = textarea.scrollHeight;
		}

		function refreshLog() {
			return readLog().then(applyLogResult);
		}

		applyLogResult(res);

		var toggleCheckbox = E('input', {
			type: 'checkbox',
			checked: 'checked',
			change: function(ev) {
				autoRefresh = !!ev.target.checked;
			}
		});

		var refreshBtn = E('button', {
			type: 'button',
			'class': 'btn cbi-button cbi-button-action',
			click: refreshLog
		}, _('Refresh'));

		poll.add(function() {
			if (!autoRefresh) {
				return Promise.resolve();
			}
			return refreshLog();
		}, 5);

		return E('div', { 'class': 'cbi-section' }, [
			E('h2', {}, _('RPT Log')),
			E('div', {
				style: 'display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:10px;margin-bottom:8px;'
			}, [
				E('label', { style: 'display:inline-flex;align-items:center;gap:6px;cursor:pointer;' }, [
					toggleCheckbox,
					E('span', {}, _('Auto-refresh (5s)'))
				]),
				refreshBtn
			]),
			textarea
		]);
	},

	handleSaveApply: null,
	handleSave: null,
	handleReset: null
});
