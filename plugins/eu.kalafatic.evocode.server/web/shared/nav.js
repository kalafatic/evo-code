/*
 * EVO-Code page navigation — shared by the inference (index.html), settings and
 * control-room pages.
 *
 * The pages are plain HTTP pages: in an external browser the links navigate
 * normally. Inside the EVO-Code RCP harness editor the same pages run embedded in
 * SWT Browsers; the editor installs optional JavaScript functions
 * (evoCodeSwitchPage / evoCodePickFolder) so the links switch the editor page instead
 * of reloading a browser tab, and the folder button opens a native directory
 * chooser. Both enhancements degrade gracefully to standard links / manual path
 * entry when the embedded bridge is unavailable.
 */
(function () {
    "use strict";

    function hasBridge(name) {
        return typeof window[name] === "function";
    }

    /** Switches to an editor page when embedded, otherwise navigates to the URL. */
    function switchPage(page, fallbackUrl) {
        if (page && hasBridge("evoCodeSwitchPage")) {
            try {
                window.evoCodeSwitchPage(page);
                return;
            } catch (e) {
                /* bridge failed: fall through to normal navigation */
            }
        }
        if (fallbackUrl) {
            window.location.href = fallbackUrl;
        }
    }

    function wireLinks() {
        var links = document.querySelectorAll("[data-evo-code-page]");
        for (var i = 0; i < links.length; i++) {
            (function (link) {
                link.addEventListener("click", function (event) {
                    // Keep modified clicks (new tab/window) behaving natively.
                    if (event.ctrlKey || event.metaKey || event.shiftKey
                        || event.button !== 0) {
                        return;
                    }
                    event.preventDefault();
                    switchPage(link.getAttribute("data-evo-code-page"),
                        link.getAttribute("href"));
                });
            })(links[i]);
        }
    }

    if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", wireLinks);
    } else {
        wireLinks();
    }

    window.EvoCodeNav = {
        switchPage: switchPage,
        hasFolderBridge: function () { return hasBridge("evoCodePickFolder"); },
        /** Returns the selected folder, or null when cancelled/unavailable. */
        pickFolder: function (initial) {
            if (!hasBridge("evoCodePickFolder")) {
                return null;
            }
            try {
                return window.evoCodePickFolder(initial || "") || null;
            } catch (e) {
                return null;
            }
        },
        /**
         * Selects a workspace on the inference page. When embedded, the editor
         * bridge updates the already-loaded Web page and switches to it; in an
         * external browser the selection is persisted and the page is opened.
         */
        selectWorkspace: function (id) {
            if (!id) {
                return;
            }
            try {
                localStorage.setItem("evo-code.workspace.id", id);
            } catch (e) { /* storage unavailable */ }
            if (hasBridge("evoCodeSelectWorkspace")) {
                try {
                    window.evoCodeSelectWorkspace(id);
                    return;
                } catch (e) {
                    /* fall through to navigation */
                }
            }
            window.location.href = "index.html";
        }
    };
})();
