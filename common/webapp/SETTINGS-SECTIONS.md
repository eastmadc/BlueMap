# Settings sections (fork prototype)

This branch adds a small extension point to the current BlueMap webapp. It is not
an upstream API and makes no compatibility claim for the Atlas rewrite.

An addon loaded through BlueMap's existing `scripts` setting can use:

```js
const content = document.createElement("div");
const label = document.createElement("label");
const checkbox = document.createElement("input");
checkbox.type = "checkbox";
label.append(checkbox, " Show my addon");
content.append(label);
const unregister = window.bluemap.registerSettingsSection("example:display", {
    title: "My addon",
    element: content,
    reset: () => localStorage.removeItem("example:display")
});
// On addon teardown: unregister();
```

Use a nonempty, unique id, a text title, and an Element from this page. The same
element cannot occupy two sections. Registering an existing id replaces it;
calling an older cleanup function will not remove the replacement. Cleanup is
idempotent. Closing/reopening Settings preserves the element and its listeners.
The menu owns mounting; the addon owns its event listeners and any cleanup.

This API does not save preferences, load plugins, interpret HTML strings or change
server settings. Addons own their controls and may use existing BlueMap settings
helpers. Feature-detect the function and keep a fallback for stock BlueMap.

Run `npm ci`, `npm run build`, and `npm exec eslint -- src/js/BlueMapApp.js
src/components/Menu/SettingsMenu.vue --no-fix`. For the real Vue/DOM regression,
run `npm run dev -- --host 127.0.0.1` and open
`/tests/settings-sections.html`; the page reports pass/fail and preserves results
in `window.settingsSectionTestResult`. It uses the installed Vue/Vite code and no
new test dependency.

For a negative control, append `?without-api=1`; the same page must fail its first
check when the public API method is removed from the test instance.

`reset` is optional and synchronous. Reset All Settings calls each current addon
callback before saving BlueMap's reset flag and reloading. Use it to clear only
your addon's preferences; BlueMap never clears all localStorage. An exception in
one callback is logged without stopping the others or BlueMap's reset. Removed
or replaced registrations are skipped, and registrations added during a reset
wait until the next reset. Without a callback, existing addon behavior is unchanged.
