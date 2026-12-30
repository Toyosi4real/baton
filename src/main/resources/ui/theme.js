'use strict';

// Runs before the page is drawn, so it never flashes in the other theme. It is a file of its own, not a script in the
// page, so the console can be served under a policy that runs no inline script at all.
(function () {
  var t = localStorage.getItem('baton-theme') || (matchMedia('(prefers-color-scheme: light)').matches ? 'light' : 'dark');
  document.documentElement.dataset.theme = t;
})();
