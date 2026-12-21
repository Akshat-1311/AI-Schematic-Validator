(function () {
    "use strict";

    const ALLOWED = /\.pdf$/i;
    const authGate = document.getElementById("auth-gate");
    const appMain = document.getElementById("app-main");
    const authStatus = document.getElementById("auth-status");
    const githubLoginButton = document.getElementById("github-login-button");
    const deviceFlowBox = document.getElementById("device-flow-box");
    const deviceUserCode = document.getElementById("device-user-code");
    const deviceCopyCode = document.getElementById("device-copy-code");
    const deviceOpenLink = document.getElementById("device-open-link");
    const deviceCancel = document.getElementById("device-cancel");
    const authUser = document.getElementById("auth-user");
    const signOutButton = document.getElementById("sign-out");
    let devicePollTimer = null;
    let activeDeviceFlowId = null;
    const form = document.getElementById("compare-form");
    const button = document.getElementById("compare-button");
    const statusEl = document.getElementById("status");
    const resultEl = document.getElementById("result");
    const mappingSection = document.getElementById("mapping-section");
    const mappingList = document.getElementById("mapping-list");
    const reviewPanel = document.getElementById("review-panel");
    const reviewBack = document.getElementById("review-back");
    const reviewTitle = document.getElementById("review-title");
    const reviewSheets = document.getElementById("review-sheets");
    const reviewDiff = document.getElementById("review-diff");
    const reviewPromptForm = document.getElementById("review-prompt-form");
    const reviewChooseModel = document.getElementById("review-choose-model");
    const reviewEditPrompt = document.getElementById("review-edit-prompt");
    const reviewModel = document.getElementById("review-model");
    const reviewPrompt = document.getElementById("review-prompt");
    const reviewSend = document.getElementById("review-send");
    const reviewStatus = document.getElementById("review-status");
    const pairComparisons = new Map();
    let reviewReturnFocus = null;
    let reviewPair = null;
    let reviewBusy = false;
    let dialogReturnFocus = null;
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
    const creditsCount = document.getElementById("credits-count");
    const creditsTrack = document.getElementById("credits-track");
    const creditsBar = document.getElementById("credits-bar");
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
        if (event.key === "Escape" && reviewPanel.classList.contains("open")) {
            event.preventDefault();
            closeReview();
            return;
        }
        if (event.key === "Escape" && !menu.hidden) {
            closeMenu();
            menuButton.focus();
        }
    });
    reviewBack.addEventListener("click", closeReview);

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
                option.textContent = (model.id === "auto" ? model.name : model.name + " (" + model.id + ")")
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
        useModel.disabled = !option || option.disabled;
    }

    function openModelChooser(returnFocus) {
        dialogReturnFocus = returnFocus;
        closeMenu();
        modelDialog.showModal();
        loadModels();
    }

    chooseModel.addEventListener("click", function () { openModelChooser(menuButton); });
    modelDialog.addEventListener("close", restoreDialogFocus);
    document.getElementById("cancel-model").addEventListener("click", function () { modelDialog.close(); });
    refreshModels.addEventListener("click", loadModels);
    modelSelect.addEventListener("change", updateModelButton);
    useModel.addEventListener("click", function () {
        if (useModel.disabled) return;
        selectedModel = modelSelect.value;
        currentModel.textContent = "Model: " + modelSelect.selectedOptions[0].textContent;
        syncReviewModel();
        modelDialog.close();
    });

    function updatePromptButton() {
        savePrompt.disabled = loadingPrompt || savingPrompt || promptEditor.disabled || !promptEditor.value.trim();
    }

    function openPromptEditor(returnFocus) {
        dialogReturnFocus = returnFocus;
        closeMenu();
        promptDialog.showModal();
        loadPromptEditor();
    }

    async function loadPromptEditor() {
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
    }

    function restoreDialogFocus() {
        const target = dialogReturnFocus;
        dialogReturnFocus = null;
        if (target && document.contains(target)) target.focus();
        else menuButton.focus();
    }

    function syncReviewModel() {
        reviewModel.textContent = currentModel.textContent;
    }

    editPrompt.addEventListener("click", function () { openPromptEditor(menuButton); });
    promptEditor.addEventListener("input", updatePromptButton);
    cancelPrompt.addEventListener("click", function () { promptDialog.close(); });
    promptDialog.addEventListener("cancel", function (event) {
        if (savingPrompt) event.preventDefault();
    });
    promptDialog.addEventListener("close", restoreDialogFocus);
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
            if (reviewPanel.classList.contains("open")) {
                setStatus("System prompt saved. The next response for this pair will use it.", false, reviewStatus);
            }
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
            : "Send a prompt anytime, with or without PDFs. Upload both PDFs to include schematics. Enter to send; Shift+Enter for a new line.";
    }

    function selectFile(zone, file) {
        const field = zone.dataset.field;
        const nameEl = zone.querySelector("[data-role=file-name]");

        if (!file || !ALLOWED.test(file.name)) {
            selected[field] = null;
            zone.classList.remove("has-file");
            nameEl.textContent = "";
            if (file) {
                setStatus("\"" + file.name + "\" is not a PDF.", true);
            }
            updateButton();
            return;
        }

        selected[field] = file;
        zone.classList.add("has-file");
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

    function markdownFragment(markdown) {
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
        return content;
    }

    function renderResult(markdown) {
        resultEl.replaceChildren(markdownFragment(markdown));
        resultEl.scrollTop = 0;
    }

    function pairKey(promisPage, eplanPage) {
        return promisPage + ":" + eplanPage;
    }

    function closeReview() {
        reviewPanel.classList.remove("open");
        reviewPanel.setAttribute("aria-hidden", "true");
        reviewPanel.inert = true;
        document.body.classList.remove("review-open");
        reviewPair = null;
        if (reviewReturnFocus) reviewReturnFocus.focus();
        reviewReturnFocus = null;
    }

    function comparisonId(imageUrl) {
        const match = /^api\/image\/([0-9a-f-]{36})\//.exec(imageUrl || "");
        return match ? match[1] : null;
    }

    reviewChooseModel.addEventListener("click", function () { openModelChooser(reviewChooseModel); });
    reviewEditPrompt.addEventListener("click", function () { openPromptEditor(reviewEditPrompt); });
    reviewPrompt.addEventListener("keydown", function (event) {
        if (event.key === "Enter" && !event.shiftKey) {
            event.preventDefault();
            reviewPromptForm.requestSubmit();
        }
    });
    reviewPromptForm.addEventListener("submit", async function (event) {
        event.preventDefault();
        const pair = reviewPair;
        if (reviewBusy || !pair || !pair.id) {
            setStatus("This pair is no longer available.", true, reviewStatus);
            return;
        }
        reviewBusy = true;
        reviewSend.disabled = true;
        reviewPrompt.disabled = true;
        setStatus("Requesting another comparison for this pair. The other pages continue in the background.", false, reviewStatus);
        try {
            const response = await fetch("api/pair", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({
                    conversationId: pair.id,
                    promisPage: pair.promisPage,
                    eplanPage: pair.eplanPage,
                    prompt: reviewPrompt.value.trim(),
                    model: selectedModel
                }),
                signal: AbortSignal.timeout(1260000)
            });
            const payload = await response.json();
            if (!response.ok || typeof payload.result !== "string" || !payload.result.trim()) {
                throw new Error(payload.error || ("Request failed with HTTP " + response.status + "."));
            }
            pairComparisons.set(pairKey(pair.promisPage, pair.eplanPage), payload.result);
            if (reviewPair && reviewPair.promisPage === pair.promisPage && reviewPair.eplanPage === pair.eplanPage) {
                reviewDiff.replaceChildren(markdownFragment(payload.result));
                setStatus("Updated this pair. The main comparison box is unchanged.", false, reviewStatus);
            }
            renderCredits(payload.credits);
        } catch (err) {
            if (reviewPair && reviewPair.promisPage === pair.promisPage && reviewPair.eplanPage === pair.eplanPage) {
                setStatus(err && err.message ? err.message : String(err), true, reviewStatus);
            }
        } finally {
            reviewBusy = false;
            reviewSend.disabled = false;
            reviewPrompt.disabled = false;
        }
    });

    function openReview(details, returnFocus) {
        const markdown = pairComparisons.get(details.dataset.pair);
        if (!markdown) return;
        reviewTitle.textContent = "PROMIS PDF page " + details.dataset.promisPage
            + " · EPLAN PDF page " + details.dataset.eplanPage;
        reviewSheets.replaceChildren();
        [["PROMIS", details.dataset.promisImage, details.dataset.promisPage],
            ["EPLAN", details.dataset.eplanImage, details.dataset.eplanPage]].forEach(function (item) {
            const figure = document.createElement("figure");
            const caption = document.createElement("figcaption");
            caption.textContent = item[0] + " PDF page " + item[2] + " — click a point to enlarge it";
            const fit = document.createElement("button");
            fit.type = "button";
            fit.className = "review-fit";
            fit.textContent = "show full sheet";
            fit.hidden = true;
            const scroller = document.createElement("div");
            scroller.className = "review-sheet";
            const img = document.createElement("img");
            img.src = item[1];
            img.alt = item[0] + " PDF page " + item[2] + " diagram";
            img.addEventListener("click", function (event) {
                const bounds = img.getBoundingClientRect();
                const xRatio = bounds.width > 0 ? (event.clientX - bounds.left) / bounds.width : 0.5;
                const yRatio = bounds.height > 0 ? (event.clientY - bounds.top) / bounds.height : 0.5;
                if (!img.classList.contains("zoomed")) {
                    img.classList.add("zoomed");
                    img.style.width = Math.max(img.naturalWidth || 0, scroller.clientWidth * 2, bounds.width) + "px";
                    fit.hidden = false;
                }
                scroller.scrollLeft = xRatio * img.offsetWidth - scroller.clientWidth / 2;
                scroller.scrollTop = yRatio * img.offsetHeight - scroller.clientHeight / 2;
            });
            fit.addEventListener("click", function () {
                img.classList.remove("zoomed");
                img.style.width = "";
                scroller.scrollLeft = 0;
                scroller.scrollTop = 0;
                fit.hidden = true;
            });
            caption.append(fit);
            scroller.append(img);
            figure.append(caption, scroller);
            reviewSheets.append(figure);
        });
        reviewDiff.replaceChildren(markdownFragment(markdown));
        reviewPair = {
            id: comparisonId(details.dataset.promisImage),
            promisPage: Number(details.dataset.promisPage),
            eplanPage: Number(details.dataset.eplanPage)
        };
        reviewPrompt.value = "";
        setStatus("", false, reviewStatus);
        syncReviewModel();
        reviewReturnFocus = returnFocus;
        reviewPanel.classList.add("open");
        reviewPanel.setAttribute("aria-hidden", "false");
        reviewPanel.inert = false;
        document.body.classList.add("review-open");
        reviewBack.focus();
    }

    function attachReviewLink(details) {
        if (!details || details.querySelector(".view-comparison") || !pairComparisons.has(details.dataset.pair)) return;
        const action = document.createElement("p");
        action.className = "mapping-review";
        const link = document.createElement("button");
        link.type = "button";
        link.className = "view-comparison";
        link.textContent = "view comparison";
        link.addEventListener("click", function () {
            openReview(details, link);
        });
        action.append(link);
        details.append(action);
    }

    function renderMapping(pairs) {
        if (!Array.isArray(pairs)) throw new Error("Invalid diagram mapping from the server.");
        const fragment = document.createDocumentFragment();
        const buckets = {
            matched: [],
            uncertain: [],
            unmatched: []
        };
        pairs.forEach(function (pair) {
            if (!pair || !["matched", "uncertain", "unmatched"].includes(pair.status)
                    || (!pair.promis && !pair.eplan) || typeof pair.reason !== "string") {
                throw new Error("Invalid diagram mapping entry from the server.");
            }
            const details = document.createElement("details");
            const summary = document.createElement("summary");
            const label = function (side, diagram) {
                if (!diagram) return side + ": no confirmed page";
                if (!Number.isSafeInteger(diagram.page) || diagram.page < 1
                        || typeof diagram.image !== "string"
                        || !/^api\/image\/[0-9a-f-]{36}\/(promis|eplan)\/[1-9][0-9]{0,8}$/.test(diagram.image)) {
                    throw new Error("Invalid mapped page from the server.");
                }
                return side + ": PDF page " + diagram.page;
            };
            const promisLabel = label("PROMIS", pair.promis);
            const eplanLabel = label("EPLAN", pair.eplan);
            summary.textContent = promisLabel + " | " + eplanLabel + " — " + pair.status;
            if (pair.promis && pair.eplan) {
                details.dataset.pair = pairKey(pair.promis.page, pair.eplan.page);
                details.dataset.promisPage = String(pair.promis.page);
                details.dataset.eplanPage = String(pair.eplan.page);
                details.dataset.promisImage = pair.promis.image;
                details.dataset.eplanImage = pair.eplan.image;
            }
            details.append(summary);
            const reason = document.createElement("p");
            reason.textContent = pair.reason;
            details.append(reason);
            const images = document.createElement("div");
            images.className = "mapping-images";
            [[pair.promis, promisLabel], [pair.eplan, eplanLabel]].forEach(function (item) {
                if (!item[0]) return;
                const figure = document.createElement("figure");
                const caption = document.createElement("figcaption");
                caption.textContent = item[1];
                const img = document.createElement("img");
                img.src = item[0].image;
                img.alt = item[1] + " diagram page";
                img.loading = "lazy";
                img.addEventListener("error", function () {
                    caption.textContent = item[1] + " — image unavailable";
                });
                const link = document.createElement("a");
                link.href = item[0].image;
                link.target = "_blank";
                link.rel = "noopener noreferrer";
                link.append(img);
                figure.append(caption, link);
                images.append(figure);
            });
            details.append(images);
            attachReviewLink(details);
            buckets[pair.status].push(details);
        });
        if (!pairs.length) {
            const empty = document.createElement("p");
            empty.textContent = "No diagram pages were identified.";
            fragment.append(empty);
        } else {
            const total = pairs.length;
            [["matched", "Matched"], ["uncertain", "Uncertain"], ["unmatched", "Unmatched"]]
                .forEach(function (group) {
                    const entries = buckets[group[0]];
                    if (!entries.length) return;
                    const heading = document.createElement("h4");
                    heading.textContent = group[1] + " (" + entries.length + "/" + total + ")";
                    fragment.append(heading);
                    entries.forEach(function (details) {
                        fragment.append(details);
                    });
                });
        }
        mappingList.replaceChildren(fragment);
        mappingSection.hidden = false;
    }

    async function readComparisonStream(response, requestStatus, onPartial) {
        if (!response.body) throw new Error("The comparison stream is unavailable.");
        const reader = response.body.getReader();
        const decoder = new TextDecoder();
        let buffer = "";
        let partial = "";
        let completed = null;
        try {
            while (true) {
                const chunk = await reader.read();
                buffer += decoder.decode(chunk.value || new Uint8Array(), { stream: !chunk.done });
                let newline;
                while ((newline = buffer.indexOf("\n")) !== -1) {
                    const line = buffer.slice(0, newline);
                    buffer = buffer.slice(newline + 1);
                    if (!line.trim()) continue;
                    const event = JSON.parse(line);
                    if (completed) throw new Error("Unexpected data after comparison completion.");
                    if (event.type === "progress" && typeof event.message === "string") {
                        setStatus(event.message, false, requestStatus);
                    } else if (event.type === "credits") {
                        renderCredits(event);
                    } else if (event.type === "mapping") {
                        renderMapping(event.pairs);
                        setStatus("Matching complete. Comparing accepted pairs...", false, requestStatus);
                    } else if (event.type === "comparison" && typeof event.result === "string" && event.result.trim()) {
                        if (Number.isSafeInteger(event.promisPage) && event.promisPage > 0
                                && Number.isSafeInteger(event.eplanPage) && event.eplanPage > 0) {
                            pairComparisons.set(pairKey(event.promisPage, event.eplanPage), event.result);
                            attachReviewLink(mappingList.querySelector(
                                'details[data-pair="' + pairKey(event.promisPage, event.eplanPage) + '"]'));
                        }
                        partial += event.result + "\n\n";
                        renderResult(partial);
                        onPartial();
                        setStatus("Compared PROMIS page " + event.promisPage + " with EPLAN page "
                            + event.eplanPage + ". Continuing...", false, requestStatus);
                    } else if (event.type === "done") {
                        renderCredits(event.credits);
                        completed = event;
                    } else if (event.type === "error" && typeof event.error === "string") {
                        throw new Error(event.error);
                    } else {
                        throw new Error("Unexpected comparison stream event.");
                    }
                }
                if (chunk.done) break;
            }
            if (buffer.trim() || !completed) throw new Error("The comparison stream ended before completion.");
            return completed;
        } catch (err) {
            try {
                await reader.cancel();
            } catch (cancelError) {
                console.error("Unable to cancel the comparison stream:", cancelError);
            }
            throw err;
        } finally {
            reader.releaseLock();
        }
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
            setStatus("Please upload both PROMIS and EPLAN PDFs before comparing.", true);
            return;
        }

        let url;
        let options;
        let partialReceived = false;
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
        if (url === "api/compare") {
            pairComparisons.clear();
            reviewReturnFocus = null;
            closeReview();
            mappingList.replaceChildren();
            mappingSection.hidden = true;
        }
        setStatus(isUserPrompt ? "Processing your prompt..." :
            "Processing… matching diagrams by device tags, then comparing each pair.", false, requestStatus);
        setBusy(true);

        try {
            const response = await fetch(url, options);
            if (!response.ok) {
                const payload = await response.json();
                if (isUserPrompt && response.status === 410) {
                    conversationId = null;
                    conversationFiles = null;
                }
                throw new Error(payload.error || ("Request failed with HTTP " + response.status + "."));
            }
            const contentType = response.headers.get("Content-Type") || "";
            const payload = contentType.toLowerCase().startsWith("application/x-ndjson")
                ? await readComparisonStream(response, requestStatus, function () { partialReceived = true; })
                : await response.json();
            if (typeof payload.result !== "string" || !payload.result.trim()
                    || typeof payload.conversationId !== "string" || !payload.conversationId) {
                throw new Error("Unexpected response from the server.");
            }

            renderResult(payload.result);
            renderCredits(payload.credits);
            resultEl.classList.remove("error");
            conversationId = payload.conversationId;
            conversationFiles = { promis: selected.promis, eplan: selected.eplan };
            if (isUserPrompt) userPrompt.value = "";
            setStatus("Completed in " + formatElapsed(Date.now() - started) + ".", false, requestStatus);
        } catch (err) {
            const message = err && err.message ? err.message : String(err);
            if (!isUserPrompt && !partialReceived) {
                resultEl.textContent = "Error: " + message;
                resultEl.classList.add("error");
            }
            setStatus(partialReceived ? "Comparison stopped; completed results are shown. " + message
                : isUserPrompt ? message : "Comparison failed: " + message, true, requestStatus);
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

    function renderCredits(credits) {
        if (!credits || typeof credits.used !== "number" || typeof credits.limit !== "number") return;
        const unlimited = credits.unlimited === true;
        const fromRemaining = Number(credits.remainingPercent);
        const raw = unlimited ? 100
            : Number.isFinite(fromRemaining) ? Math.min(100, Math.max(0, 100 - fromRemaining))
            : credits.limit > 0 ? Math.min(100, Math.max(0, credits.used / credits.limit * 100)) : 0;
        const percent = unlimited ? 100 : Math.floor(raw);
        creditsBar.style.width = percent + "%";
        creditsTrack.setAttribute("aria-valuenow", String(Math.round(percent)));
        const reset = credits.resetDate ? new Date(credits.resetDate) : null;
        const resetLabel = reset && !Number.isNaN(reset.getTime())
            ? " · resets " + reset.toLocaleDateString(undefined, { day: "numeric", month: "short", year: "numeric" })
            : "";
        creditsCount.textContent = unlimited
            ? "Unlimited" + resetLabel
            : credits.used.toLocaleString() + " / " + credits.limit.toLocaleString()
                + " used (" + percent + "%)" + resetLabel;
    }

    async function refreshCredits() {
        creditsCount.textContent = "Loading credits…";
        try {
            const response = await fetch("api/credits", { cache: "no-store", signal: AbortSignal.timeout(150000) });
            if (response.status === 401) {
                showLoginGate("Your session expired. Sign in with GitHub to continue.", true, true);
                return;
            }
            const payload = await response.json();
            if (!response.ok || !payload.credits) {
                throw new Error(payload.error || "Credits unavailable");
            }
            renderCredits(payload.credits);
        } catch (err) {
            creditsCount.textContent = "Credits unavailable";
            creditsBar.className = "credits-bar";
            creditsBar.style.width = "0%";
            creditsTrack.setAttribute("aria-valuenow", "0");
        }
    }

    function stopDeviceFlow() {
        if (devicePollTimer !== null) {
            clearTimeout(devicePollTimer);
            devicePollTimer = null;
        }
        activeDeviceFlowId = null;
        deviceFlowBox.hidden = true;
        githubLoginButton.disabled = false;
    }

    function showLoginGate(message, isError, canLogin) {
        stopDeviceFlow();
        appMain.hidden = true;
        authGate.hidden = false;
        authStatus.textContent = message || "";
        authStatus.classList.toggle("error", Boolean(isError));
        githubLoginButton.hidden = !canLogin;
    }

    function showApp(user) {
        stopDeviceFlow();
        authGate.hidden = true;
        appMain.hidden = false;
        const label = user && user.name && user.name !== user.login
            ? user.name + " (@" + user.login + ")"
            : "@" + (user ? user.login : "github");
        authUser.textContent = "Signed in as " + label;
        updateButton();
        refreshCredits();
    }

    function scheduleDevicePoll(flowId, intervalSeconds) {
        devicePollTimer = setTimeout(async function () {
            if (activeDeviceFlowId !== flowId) return;
            try {
                const response = await fetch("api/auth/device/poll", {
                    method: "POST",
                    headers: { "Content-Type": "application/json" },
                    body: JSON.stringify({ flowId: flowId })
                });
                const payload = await response.json();
                if (activeDeviceFlowId !== flowId) return;
                if (payload.status === "complete" && payload.user) {
                    showApp(payload.user);
                    return;
                }
                if (payload.status === "pending") {
                    const nextInterval = Math.max(5, Number(payload.interval) || intervalSeconds || 5);
                    scheduleDevicePoll(flowId, nextInterval);
                    return;
                }
                showLoginGate(payload.error || "GitHub sign-in did not complete. Please try again.", true, true);
            } catch (err) {
                if (activeDeviceFlowId !== flowId) return;
                scheduleDevicePoll(flowId, Math.max(5, intervalSeconds || 5));
            }
        }, Math.max(5, intervalSeconds || 5) * 1000);
    }

    githubLoginButton.addEventListener("click", async function () {
        if (githubLoginButton.disabled) return;
        githubLoginButton.disabled = true;
        authStatus.classList.remove("error");
        authStatus.textContent = "Connecting to GitHub…";
        try {
            const response = await fetch("api/auth/device/start", { method: "POST" });
            const payload = await response.json();
            if (!response.ok || !payload.flowId || !payload.userCode) {
                throw new Error(payload.error || ("Unable to start GitHub sign-in (HTTP " + response.status + ")."));
            }
            activeDeviceFlowId = payload.flowId;
            deviceUserCode.textContent = payload.userCode;
            deviceOpenLink.href = payload.verificationUri || "https://github.com/login/device";
            deviceCopyCode.textContent = "Copy";
            githubLoginButton.hidden = true;
            deviceFlowBox.hidden = false;
            authStatus.textContent = "Waiting for GitHub authorization…";
            scheduleDevicePoll(payload.flowId, payload.interval || 5);
        } catch (err) {
            showLoginGate(err && err.message ? err.message : String(err), true, true);
        }
    });

    async function copyDeviceCode() {
        const code = deviceUserCode.textContent.trim();
        if (!code || !navigator.clipboard) return;
        try {
            await navigator.clipboard.writeText(code);
            deviceCopyCode.textContent = "Copied!";
            setTimeout(function () { deviceCopyCode.textContent = "Copy"; }, 2000);
        } catch (ignored) {
            // Clipboard may be restricted; user can still select and copy the code manually.
        }
    }

    deviceCopyCode.addEventListener("click", copyDeviceCode);
    deviceOpenLink.addEventListener("click", copyDeviceCode);
    deviceCancel.addEventListener("click", function () {
        showLoginGate("Sign in with your GitHub account to continue.", false, true);
    });

    signOutButton.addEventListener("click", async function () {
        closeMenu();
        try {
            await fetch("api/auth/logout", { method: "POST" });
        } catch (ignored) {
            // Best-effort sign-out; clear UI state regardless.
        }
        conversationId = null;
        conversationFiles = null;
        selectedModel = null;
        showLoginGate("You have been signed out.", false, true);
    });

    async function checkAuth() {
        const params = new URLSearchParams(window.location.search);
        const authError = params.get("authError");
        if (authError !== null) {
            params.delete("authError");
            const clean = window.location.pathname + (params.toString() ? "?" + params.toString() : "");
            window.history.replaceState({}, "", clean);
        }
        try {
            const response = await fetch("api/auth/me", { cache: "no-store", signal: AbortSignal.timeout(15000) });
            const payload = await response.json();
            if (payload && payload.authenticated && payload.user) {
                showApp(payload.user);
                return;
            }
            if (payload && payload.oauthConfigured === false) {
                showLoginGate(authError || "GitHub OAuth is not configured on the server. Set GITHUB_CLIENT_ID and restart.",
                    true, false);
                return;
            }
            showLoginGate(authError || "Sign in with your GitHub account to continue.", Boolean(authError), true);
        } catch (err) {
            showLoginGate("Unable to check sign-in status: " + (err && err.message ? err.message : String(err)), true, true);
        }
    }

    updateButton();
    checkAuth();
})();
