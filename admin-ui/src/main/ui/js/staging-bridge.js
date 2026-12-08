import { escapeHtml } from "./controls/display.js";
import { closeFormModal, openFormModal } from "./controls/modal.js";
import { showToast } from "./controls/toast.js";

// admin/assets/staging.js is a classic script that resolves these shell helpers as globals.
// Without them it would skip HTML escaping and never open its session form.
function exposeStagingShellHelpers() {
  Object.assign(window, { escapeHtml, showToast, openFormModal, closeFormModal });
}

export { exposeStagingShellHelpers };
