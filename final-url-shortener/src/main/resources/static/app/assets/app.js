/*
 * Web interface behaviour. Loaded with "defer" from the jar; no inline handlers (the CSP forbids them).
 * Copy-to-clipboard: a button with data-copy-target="<id>" copies the text of that element, and reports the
 * result in the element named by data-copy-status (an aria-live region), if present.
 * Does nothing on pages without such buttons. It reads and stores no credentials.
 */
(function () {
  'use strict';

  function report(statusId, message) {
    if (!statusId) {
      return;
    }
    var status = document.getElementById(statusId);
    if (status) {
      status.textContent = message;
    }
  }

  function attach(button) {
    button.addEventListener('click', function () {
      var target = document.getElementById(button.getAttribute('data-copy-target'));
      var statusId = button.getAttribute('data-copy-status');
      if (!target) {
        return;
      }
      var text = (target.textContent || '').trim();
      if (!navigator.clipboard || typeof navigator.clipboard.writeText !== 'function') {
        report(statusId, 'Copying is not available here; select the text and copy it instead.');
        return;
      }
      navigator.clipboard.writeText(text).then(function () {
        report(statusId, 'Copied to clipboard');
      }, function () {
        report(statusId, 'Copy failed; select the text and copy it instead.');
      });
    });
  }

  function init() {
    var buttons = document.querySelectorAll('[data-copy-target]');
    for (var i = 0; i < buttons.length; i++) {
      attach(buttons[i]);
    }
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
}());
