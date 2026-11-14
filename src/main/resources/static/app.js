(function () {
    "use strict";

    const ALLOWED = /\.(png|jpe?g|gif)$/i;
    const form = document.getElementById("compare-form");
    const button = document.getElementById("compare-button");
    const statusEl = document.getElementById("status");
    const resultEl = document.getElementById("result");
    const loader = document.getElementById("loader");
    const elapsedEl = document.getElementById("elapsed");
    const zones = Array.from(document.querySelectorAll(".dropzone"));
    const selected = { promis: null, eplan: null };
    const followupForm = document.getElementById("followup-form");
    const userPrompt = document.getElementById("user-prompt");
    const sendPrompt = document.getElementById("send-prompt");
    const followupHint = document.getElementById("followup-hint");
    const followupStatus = document.getElementById("followup-status");
    let conversationId = null;
    let conversationFiles = null;
    let busy = false;
    const menuButton = document.getElementById("menu-button");
    const menu = document.getElementById("header-menu");
    const chooseModel = document.getElementById("choose-model");
    const modelDialog = document.getElementById("model-dialog");
    const modelSelect = document.getElementById("model-select");
    const modelStatus = document.getElementById("model-status");
    const refreshModels = document.getElementById("refresh-models");
    const useModel = document.getElementById("use-model");
    const currentModel = document.getElementById("current-model");
    let selectedModel = null;
    let defaultModel = null;
    let loadingModels = false;
    const editPrompt = document.getElementById("edit-prompt");
    const promptDialog = document.getElementById("prompt-dialog");
    const promptEditor = document.getElementById("prompt-editor");
    const promptStatus = document.getElementById("prompt-status");
    const cancelPrompt = document.getElementById("cancel-prompt");
    const savePrompt = document.getElementById("save-prompt");
    let loadingPrompt = false;
    let savingPrompt = false;

    function closeMenu() {
        menu.hidden = true;
        menuButton.setAttribute("aria-expanded", "false");
    }

    menuButton.addEventListener("click", function () {
        menu.hidden = !menu.hidden;
        menuButton.setAttribute("aria-expanded", String(!menu.hidden));
        if (!menu.hidden) chooseModel.focus();
    });
    document.addEventListener("click", function (event) {
        if (!event.target.closest(".header-menu")) closeMenu();
    });
    document.addEventListener("keydown", function (event) {
        if (event.key === "Escape" && !menu.hidden) {
            closeMenu();
            menuButton.focus();
        }
    });

    async function loadModels() {
        if (loadingModels) return;
        loadingModels = true;
        modelSelect.replaceChildren();
        modelSelect.disabled = true;
        useModel.disabled = true;
        refreshModels.disabled = true;
        modelStatus.classList.remove("error");
        modelStatus.textContent = "Loading models...";
        try {
            const response = await fetch("api/models", { signal: AbortSignal.timeout(150000) });
            const payload = await response.json();
            if (!response.ok) throw new Error(payload.error || ("Request failed with HTTP " + response.status + "."));
            if (!Array.isArray(payload.models) || typeof payload.defaultModel !== "string"
                    || !payload.models.every(function (model) {
                        return typeof model.id === "string" && typeof model.name === "string"
                            && typeof model.vision === "boolean" && typeof model.available === "boolean";
                    })) {
                throw new Error("Unexpected model list from the server.");
            }
            defaultModel = payload.defaultModel;
            if (!selectedModel) currentModel.textContent = "Model: " + defaultModel + " (server default)";
            payload.models.forEach(function (model) {
                const option = document.createElement("option");
                option.value = model.id;
                option.textContent = model.name + " (" + model.id + ")"
                    + (!model.available ? " - disabled by policy" : !model.vision ? " - no image support" : "");
                option.disabled = !model.available || !model.vision;
                modelSelect.append(option);
            });
            modelSelect.value = selectedModel || defaultModel;
            modelSelect.disabled = false;
            updateModelButton();
            modelStatus.textContent = payload.models.length
                ? "Select a model below. Models without image support or disabled by policy cannot be selected."
                : "No models are available. Check the server's Copilot sign-in and subscription, then refresh.";
        } catch (err) {
            modelStatus.textContent = err && err.message ? err.message : String(err);
            modelStatus.classList.add("error");
        } finally {
            loadingModels = false;
            refreshModels.disabled = false;
        }
    }

    function updateModelButton() {
        const option = modelSelect.selectedOptions[0];
        useModel.disabled = busy || !option || option.disabled;
    }

    chooseModel.addEventListener("click", function () {
        closeMenu();
        modelDialog.showModal();
        loadModels();
    });
    modelDialog.addEventListener("close", function () { menuButton.focus(); });
    document.getElementById("cancel-model").addEventListener("click", function () { modelDialog.close(); });
    refreshModels.addEventListener("click", loadModels);
    modelSelect.addEventListener("change", updateModelButton);
    useModel.addEventListener("click", function () {
        if (useModel.disabled) return;
        selectedModel = modelSelect.value;
        currentModel.textContent = "Model: " + modelSelect.selectedOptions[0].textContent;
        modelDialog.close();
    });

    function updatePromptButton() {
        savePrompt.disabled = busy || loadingPrompt || savingPrompt || promptEditor.disabled || !promptEditor.value.trim();
    }

    editPrompt.addEventListener("click", async function () {
        closeMenu();
        promptDialog.showModal();
        if (loadingPrompt) return;
        loadingPrompt = true;
        promptEditor.value = "";
        promptEditor.disabled = true;
        updatePromptButton();
        promptStatus.classList.remove("error");
        promptStatus.textContent = "Loading system prompt...";
        try {
            const response = await fetch("api/prompt", { signal: AbortSignal.timeout(30000) });
            const payload = await response.json();
            if (!response.ok) throw new Error(payload.error || ("Request failed with HTTP " + response.status + "."));
            if (typeof payload.prompt !== "string") throw new Error("Unexpected prompt response from the server.");
            promptEditor.value = payload.prompt;
            promptEditor.disabled = false;
            promptStatus.textContent = "";
            if (promptDialog.open) promptEditor.focus();
        } catch (err) {
            promptStatus.textContent = err && err.message ? err.message : String(err);
            promptStatus.classList.add("error");
        } finally {
            loadingPrompt = false;
            updatePromptButton();
        }
    });
    promptEditor.addEventListener("input", updatePromptButton);
    cancelPrompt.addEventListener("click", function () { promptDialog.close(); });
    promptDialog.addEventListener("cancel", function (event) {
        if (savingPrompt) event.preventDefault();
    });
    promptDialog.addEventListener("close", function () { menuButton.focus(); });
    savePrompt.addEventListener("click", async function () {
        if (savePrompt.disabled) return;
        savingPrompt = true;
        promptEditor.disabled = true;
        cancelPrompt.disabled = true;
        updatePromptButton();
        promptStatus.classList.remove("error");
        promptStatus.textContent = "Saving system prompt...";
        try {
            const response = await fetch("api/prompt", {
                method: "PUT",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ prompt: promptEditor.value }),
                signal: AbortSignal.timeout(30000)
            });
            const payload = await response.json();
            if (!response.ok) throw new Error(payload.error || ("Request failed with HTTP " + response.status + "."));
            if (typeof payload.message !== "string") throw new Error("Unexpected save response from the server.");
            setStatus("System prompt saved. Future comparisons will use the updated prompt.", false);
            promptDialog.close();
        } catch (err) {
            promptStatus.textContent = err && err.message ? err.message : String(err);
            promptStatus.classList.add("error");
        } finally {
            savingPrompt = false;
            promptEditor.disabled = false;
            cancelPrompt.disabled = false;
            updatePromptButton();
        }
    });

    function setStatus(message, isError, target = statusEl) {
        target.textContent = message;
        target.classList.toggle("error", Boolean(isError));
    }

    function hasConversation() {
        return conversationId && conversationFiles
            && selected.promis === conversationFiles.promis && selected.eplan === conversationFiles.eplan;
    }

    function updateButton() {
        button.disabled = busy;
        const available = Boolean(hasConversation());
        userPrompt.disabled = busy;
        sendPrompt.disabled = busy;
        followupHint.textContent = available
            ? "Continue this conversation. Enter to send; Shift+Enter for a new line. Each reply replaces the result above."
            : "Send a prompt anytime, with or without images. Upload both images to include schematics. Enter to send; Shift+Enter for a new line.";
    }

    function selectFile(zone, file) {
        const field = zone.dataset.field;
        const preview = zone.querySelector(".dropzone-preview");
        const nameEl = zone.querySelector("[data-role=file-name]");

        if (preview.src) {
            URL.revokeObjectURL(preview.src);
            preview.removeAttribute("src");
        }

        if (!file || !ALLOWED.test(file.name)) {
            selected[field] = null;
            zone.classList.remove("has-file");
            preview.hidden = true;
            nameEl.textContent = "";
            if (file) {
                setStatus("\"" + file.name + "\" is not a PNG, JPG or GIF image.", true);
            }
            updateButton();
            return;
        }

        selected[field] = file;
        zone.classList.add("has-file");
        preview.src = URL.createObjectURL(file);
        preview.hidden = false;
        nameEl.textContent = file.name;
        setStatus("", false);
        updateButton();
    }

    zones.forEach(function (zone) {
        const input = zone.querySelector("input[type=file]");

        input.addEventListener("change", function () {
            selectFile(zone, input.files[0] || null);
        });

        zone.addEventListener("keydown", function (e) {
            if (!busy && (e.key === "Enter" || e.key === " ")) {
                e.preventDefault();
                input.click();
            }
        });

        ["dragenter", "dragover"].forEach(function (type) {
            zone.addEventListener(type, function (e) {
                e.preventDefault();
                if (!busy) {
                    zone.classList.add("dragover");
                }
            });
        });

        ["dragleave", "drop"].forEach(function (type) {
            zone.addEventListener(type, function (e) {
                e.preventDefault();
                zone.classList.remove("dragover");
            });
        });

        zone.addEventListener("drop", function (e) {
            if (busy || !e.dataTransfer || !e.dataTransfer.files.length) {
                return;
            }
            const file = e.dataTransfer.files[0];
            try {
                const dt = new DataTransfer();
                dt.items.add(file);
                input.files = dt.files;
            } catch (ignored) {
                // Older browsers cannot assign input.files; selection is still tracked below.
            }
            selectFile(zone, file);
        });
    });

    function setBusy(value) {
        busy = value;
        chooseModel.disabled = value;
        editPrompt.disabled = value;
        updateModelButton();
        loader.hidden = !value;
        resultEl.setAttribute("aria-busy", String(value));
        zones.forEach(function (zone) {
            zone.classList.toggle("disabled", value);
            zone.querySelector("input[type=file]").disabled = value;
        });
        updateButton();
    }

    function formatElapsed(ms) {
        const total = Math.floor(ms / 1000);
        const seconds = total % 60;
        return Math.floor(total / 60) + ":" + (seconds < 10 ? "0" : "") + seconds;
    }

    function renderResult(markdown) {
        if (typeof marked === "undefined" || typeof DOMPurify === "undefined") {
            throw new Error("The Markdown renderer could not load. Restart the server and refresh the page.");
        }
        const content = DOMPurify.sanitize(marked.parse(markdown, { gfm: true, async: false }), {
            ALLOWED_TAGS: ["p", "br", "hr", "h1", "h2", "h3", "h4", "h5", "h6",
                "blockquote", "ul", "ol", "li", "pre", "code", "strong", "em", "del", "s",
                "table", "thead", "tbody", "tr", "th", "td", "a"],
            ALLOWED_ATTR: ["href", "title", "align", "start"],
            RETURN_DOM_FRAGMENT: true
        });
        content.querySelectorAll("a").forEach(function (link) {
            link.target = "_blank";
            link.rel = "noopener noreferrer";
        });
        resultEl.replaceChildren(content);
        resultEl.scrollTop = 0;
    }

    resultEl.addEventListener("keydown", function (event) {
        if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === "a") {
            event.preventDefault();
            const range = document.createRange();
            range.selectNodeContents(resultEl);
            const selection = window.getSelection();
            selection.removeAllRanges();
            selection.addRange(range);
        }
    });

    async function runComparison(isUserPrompt) {
        if (busy) {
            return;
        }
        if (isUserPrompt && !userPrompt.value.trim()) {
            setStatus("Please enter a user prompt.", true, followupStatus);
            userPrompt.focus();
            return;
        }
        if (!isUserPrompt && (!selected.promis || !selected.eplan)) {
            setStatus("Please upload both PROMIS and EPLAN images before comparing.", true);
            return;
        }

        let url;
        let options;
        if (isUserPrompt && hasConversation()) {
            url = "api/followup";
            options = {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ conversationId: conversationId, prompt: userPrompt.value.trim() })
            };
        } else {
            const data = new FormData();
            if (selected.promis) data.append("promis", selected.promis, selected.promis.name);
            if (selected.eplan) data.append("eplan", selected.eplan, selected.eplan.name);
            if (isUserPrompt) data.append("prompt", userPrompt.value.trim());
            if (selectedModel) data.append("model", selectedModel);
            if (conversationId) data.append("previousConversationId", conversationId);
            conversationId = null;
            conversationFiles = null;
            if (!isUserPrompt) setStatus("", false, followupStatus);
            url = "api/compare";
            options = { method: "POST", body: data };
        }
        const requestStatus = isUserPrompt ? followupStatus : statusEl;

        const started = Date.now();
        elapsedEl.textContent = "0:00";
        const timer = setInterval(function () {
            elapsedEl.textContent = formatElapsed(Date.now() - started);
        }, 1000);

        if (!isUserPrompt) {
            resultEl.replaceChildren();
            resultEl.classList.remove("error");
        }
        setStatus(isUserPrompt ? "Processing your prompt..." :
            "Processing… the model is comparing both schematics. This can take several minutes.", false, requestStatus);
        setBusy(true);

        try {
            const response = await fetch(url, options);
            const payload = await response.json();
            if (!response.ok) {
                if (isUserPrompt && response.status === 410) {
                    conversationId = null;
                    conversationFiles = null;
                }
                throw new Error(payload.error || ("Request failed with HTTP " + response.status + "."));
            }
            if (typeof payload.result !== "string" || !payload.result.trim()
                    || typeof payload.conversationId !== "string" || !payload.conversationId) {
                throw new Error("Unexpected response from the server.");
            }

            renderResult(payload.result);
            resultEl.classList.remove("error");
            conversationId = payload.conversationId;
            conversationFiles = { promis: selected.promis, eplan: selected.eplan };
            if (isUserPrompt) userPrompt.value = "";
            setStatus("Completed in " + formatElapsed(Date.now() - started) + ".", false, requestStatus);
        } catch (err) {
            const message = err && err.message ? err.message : String(err);
            if (!isUserPrompt) {
                resultEl.textContent = "Error: " + message;
                resultEl.classList.add("error");
            }
            setStatus(isUserPrompt ? message : "Comparison failed.", true, requestStatus);
        } finally {
            clearInterval(timer);
            setBusy(false);
            if (isUserPrompt) userPrompt.focus();
        }
    }

    form.addEventListener("submit", function (e) {
        e.preventDefault();
        runComparison(false);
    });
    followupForm.addEventListener("submit", function (e) {
        e.preventDefault();
        runComparison(true);
    });
    userPrompt.addEventListener("input", updateButton);
    userPrompt.addEventListener("keydown", function (e) {
        if (e.key === "Enter" && !e.shiftKey && !e.isComposing) {
            e.preventDefault();
            if (!sendPrompt.disabled) followupForm.requestSubmit();
        }
    });

    updateButton();
})();
