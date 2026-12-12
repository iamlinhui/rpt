'use strict';
'require view';
'require fs';
'require ui';

var CERT_SPECS = [
	{
		id: 'ca_cert',
		title: _('CA Certificate'),
		path: '/etc/rpt/ca.crt',
		mode: 420, // 0644
		accept: '.crt,.pem,.cer'
	},
	{
		id: 'client_cert',
		title: _('Client Certificate'),
		path: '/etc/rpt/client.crt',
		mode: 420, // 0644
		accept: '.crt,.pem,.cer'
	},
	{
		id: 'client_key',
		title: _('Client Private Key'),
		path: '/etc/rpt/pkcs8_client.key',
		mode: 384, // 0600
		accept: '.key,.pem'
	}
];

function formatBytes(size) {
	if (typeof size !== 'number') {
		return _('Not found');
	}
	return size + ' ' + _('bytes');
}

return view.extend({
	load: function() {
		return Promise.all(CERT_SPECS.map(function(spec) {
			return Promise.all([
				L.resolveDefault(fs.read(spec.path), ''),
				L.resolveDefault(fs.stat(spec.path), null)
			]).then(function(res) {
				return {
					spec: spec,
					content: res[0] || '',
					stat: res[1]
				};
			});
		}));
	},

	render: function(items) {
		var self = this;
		this._editors = {};

		var sections = items.map(function(item) {
			var spec = item.spec;
			var statEl = E('span', {
				id: 'rpt-stat-' + spec.id,
				style: 'font-size:12px;color:#666;'
			}, item.stat ? _('Configured (%s)').format(formatBytes(item.stat.size)) : _('Not configured'));

			var textarea = E('textarea', {
				id: 'rpt-textarea-' + spec.id,
				'class': 'cbi-input-textarea',
				rows: 8,
				spellcheck: 'false',
				style: 'width:100%;font-family:monospace;font-size:12px;box-sizing:border-box;'
			});
			textarea.value = item.content;

			var fileInput = E('input', {
				type: 'file',
				accept: spec.accept,
				style: 'display:none;',
				change: function(ev) {
					var files = ev.target.files;
					if (!files || !files.length) {
						return;
					}
					var reader = new FileReader();
					reader.onload = function(loadEv) {
						textarea.value = (loadEv.target.result || '').replace(/\r\n/g, '\n');
					};
					reader.readAsText(files[0]);
					ev.target.value = '';
				}
			});

			var uploadBtn = E('button', {
				type: 'button',
				'class': 'btn cbi-button cbi-button-action',
				click: function() {
					fileInput.click();
				}
			}, _('Load from file...'));

			self._editors[spec.id] = {
				spec: spec,
				textarea: textarea,
				statEl: statEl
			};

			return E('div', { 'class': 'cbi-section' }, [
				E('h3', {}, spec.title),
				E('div', {
					style: 'display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:8px;margin-bottom:8px;'
				}, [
					E('div', {}, [
						E('code', {}, spec.path),
						' — ',
						statEl
					]),
					E('div', {}, [uploadBtn, fileInput])
				]),
				textarea
			]);
		});

		return E('div', {}, [
			E('h2', {}, _('Client Certificates')),
			E('div', { 'class': 'cbi-map-descr' },
				_('Paste PEM certificate/key contents or load them from local files. Leaving a field empty preserves the existing file.')),
			E('div', {}, sections)
		]);
	},

	handleSave: function() {
		var self = this;
		var writes = [];

		CERT_SPECS.forEach(function(spec) {
			var ed = self._editors && self._editors[spec.id];
			if (!ed) {
				return;
			}
			var raw = (ed.textarea.value || '').replace(/\r\n/g, '\n');
			if (raw.trim() === '') {
				return;
			}
			if (raw.charAt(raw.length - 1) !== '\n') {
				raw += '\n';
			}
			writes.push(
				fs.write(spec.path, raw, spec.mode).then(function() {
					return L.resolveDefault(fs.stat(spec.path), null).then(function(st) {
						ed.statEl.textContent = st
							? _('Configured (%s)').format(formatBytes(st.size))
							: _('Saved');
					});
				})
			);
		});

		if (writes.length === 0) {
			ui.addNotification(null, E('p', _('No non-empty certificate contents to save.')), 'info');
			return Promise.resolve();
		}

		return Promise.all(writes).then(function() {
			ui.addNotification(null, E('p', _('Certificates saved.')), 'info');
		}).catch(function(err) {
			ui.addNotification(null, E('p', _('Failed to save certificates: %s').format(err.message || err)), 'error');
			throw err;
		});
	},

	handleSaveApply: function() {
		return this.handleSave().then(function() {
			return fs.exec('/etc/init.d/rpt-client', ['restart']).then(function(res) {
				if (res && res.code !== 0) {
					ui.addNotification(null, E('p', _('Saved certificates, but service restart returned error: %s').format(res.stderr || ('exit ' + res.code))), 'warning');
				} else {
					ui.addNotification(null, E('p', _('Certificates applied and RPT service restarted.')), 'info');
				}
			});
		});
	},

	handleReset: null
});
