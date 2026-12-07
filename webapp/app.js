(function () {
    "use strict";

    var state = {
        mode: "encrypt",
        files: [],
        running: false,
        jobId: null,
        status: null,
        outputRoot: null,
        inplace: null,
        token: null
    };

    var el = {
        tabEncrypt: document.getElementById("tab-encrypt"),
        tabDecrypt: document.getElementById("tab-decrypt"),
        dropzone: document.getElementById("dropzone"),
        fileInput: document.getElementById("fileInput"),
        pickFilesBtn: document.getElementById("pickFilesBtn"),
        pickFolderBtn: document.getElementById("pickFolderBtn"),
        inplaceConfirm: document.getElementById("inplaceConfirm"),
        inplaceConfirmRow: document.getElementById("inplaceConfirmRow"),
        modeHint: document.getElementById("modeHint"),
        notice: document.getElementById("notice"),
        selection: document.getElementById("selection"),
        selectionSummary: document.getElementById("selectionSummary"),
        fileList: document.getElementById("fileList"),
        clearBtn: document.getElementById("clearBtn"),
        password: document.getElementById("password"),
        confirm: document.getElementById("confirm"),
        confirmArea: document.getElementById("confirmArea"),
        togglePw: document.getElementById("togglePw"),
        pwMessage: document.getElementById("pwMessage"),
        pwHint: document.getElementById("pwHint"),
        runBtn: document.getElementById("runBtn"),
        progressArea: document.getElementById("progressArea"),
        progressLabel: document.getElementById("progressLabel"),
        progressPercent: document.getElementById("progressPercent"),
        barFill: document.getElementById("barFill"),
        log: document.getElementById("log"),
        downloadArea: document.getElementById("downloadArea"),
        downloadBtn: document.getElementById("downloadBtn"),
        saveFolderBtn: document.getElementById("saveFolderBtn"),
        saveHint: document.getElementById("saveHint"),
        newRunBtn: document.getElementById("newRunBtn")
    };

    var MIN_PASSWORD = 8;

    // -----------------------------------------------------------------
    // Mode switching
    // -----------------------------------------------------------------

    function setMode(mode) {
        if (state.running || state.mode === mode) {
            return;
        }
        state.mode = mode;

        var encrypting = mode === "encrypt";
        el.tabEncrypt.classList.toggle("active", encrypting);
        el.tabDecrypt.classList.toggle("active", !encrypting);
        el.tabEncrypt.setAttribute("aria-selected", String(encrypting));
        el.tabDecrypt.setAttribute("aria-selected", String(!encrypting));

        el.confirmArea.classList.toggle("hidden", !encrypting);
        el.password.autocomplete = encrypting ? "new-password" : "current-password";
        el.password.placeholder = encrypting ? "At least 8 characters" : "Enter the password used to encrypt";
        el.pwHint.textContent = encrypting
            ? "Use a strong password of at least 8 characters. It is never stored."
            : "Use the same password that was used to encrypt the files.";
        el.modeHint.textContent = encrypting
            ? "Files are encrypted with a password you choose."
            : "Encrypted files end with .enc; other files are skipped.";

        if (state.inplace) {
            // The server stored the whole selection, so just re-filter it.
            applyInplaceSelection();
            el.inplaceConfirm.checked = false;
        } else {
            // Remove files that do not belong to the new mode.
            var before = state.files.length;
            state.files = state.files.filter(function (item) {
                var isEnc = item.path.toLowerCase().endsWith(".enc");
                return encrypting ? !isEnc : isEnc;
            });
            if (state.files.length !== before) {
                showNotice((before - state.files.length) + " file(s) removed because they do not match this mode.");
            }
        }

        resetRunOutput();
        renderFiles();
        refreshRunLabel();
        validate();
    }

    // -----------------------------------------------------------------
    // File selection
    // -----------------------------------------------------------------

    function addFiles(list) {
        if (!list || !list.length) {
            return;
        }

        var encrypting = state.mode === "encrypt";
        var existing = new Set(state.files.map(function (item) {
            return item.path.toLowerCase();
        }));
        var skipped = 0;
        var duplicates = 0;

        Array.prototype.forEach.call(list, function (file) {
            var path = (file.webkitRelativePath || file.name || "").replace(/\\/g, "/");
            if (!path) {
                return;
            }
            var lower = path.toLowerCase();
            var isEnc = lower.endsWith(".enc");

            if ((encrypting && isEnc) || (!encrypting && !isEnc)) {
                skipped++;
                return;
            }
            if (existing.has(lower)) {
                duplicates++;
                return;
            }

            existing.add(lower);
            state.files.push({ file: file, path: path });
        });

        if (skipped > 0) {
            showNotice(skipped + " file(s) skipped: " +
                (encrypting ? "already encrypted (.enc)" : "not an encrypted (.enc) file") + ".");
        } else if (duplicates > 0) {
            showNotice(duplicates + " duplicate file(s) ignored.");
        }

        renderFiles();
        validate();
    }

    // -----------------------------------------------------------------
    // Native folder selection (File System Access API, Chrome/Edge)
    // -----------------------------------------------------------------

    async function pickNativeFolder() {
        if (state.running) {
            return;
        }

        var directory;
        try {
            directory = await window.showDirectoryPicker({
                id: "fed-source-folder",
                mode: "readwrite"
            });
        } catch (error) {
            if (error && error.name === "AbortError") {
                return;
            }
            showNotice("Could not open the folder: " + describeError(error));
            return;
        }

        try {
            var files = [];
            await collectDirectory(directory, directory.name + "/", files);

            // Picking a folder starts a fresh selection so removed originals
            // cannot linger in the list.
            state.files = [];
            state.outputRoot = directory;
            addFiles(files);

            if (state.files.length === 0) {
                state.outputRoot = null;
                renderFiles();
                showNotice("No usable files were found in \"" + directory.name + "\".");
            } else {
                showNotice("Results will be saved into \"" + directory.name +
                    "\" and the selected files will be replaced.");
            }
        } catch (error) {
            state.outputRoot = null;
            showNotice("Could not read the folder: " + describeError(error));
        }
    }

    async function collectDirectory(directory, prefix, out) {
        for await (var entry of directory.values()) {
            if (entry.kind === "file") {
                var file = await entry.getFile();
                Object.defineProperty(file, "webkitRelativePath", {
                    value: prefix + entry.name
                });
                out.push(file);
            } else if (entry.kind === "directory") {
                await collectDirectory(entry, prefix + entry.name + "/", out);
            }
        }
    }

    function renderFiles() {
        el.fileList.innerHTML = "";
        el.selection.classList.toggle("hidden", state.files.length === 0);
        el.selectionSummary.textContent = summaryText();

        var shown = state.files.slice(0, 150);
        shown.forEach(function (item) {
            var li = document.createElement("li");

            var path = document.createElement("span");
            path.className = "file-path";
            path.textContent = item.path;
            path.title = item.path;

            var size = document.createElement("span");
            size.className = "file-size";
            size.textContent = formatBytes(item.file ? item.file.size : item.size);

            li.appendChild(path);
            li.appendChild(size);

            // Native selections are owned by the server, so individual removal
            // would be misleading. Clear the list and pick again instead.
            if (!state.inplace) {
                var remove = document.createElement("button");
                remove.type = "button";
                remove.className = "remove";
                remove.textContent = "\u00d7";
                remove.title = "Remove";
                remove.addEventListener("click", function () {
                    state.files = state.files.filter(function (other) {
                        return other !== item;
                    });
                    renderFiles();
                    validate();
                });
                li.appendChild(remove);
            }

            el.fileList.appendChild(li);
        });

        if (state.files.length > shown.length) {
            var more = document.createElement("li");
            more.textContent = "… and " + (state.files.length - shown.length) + " more file(s)";
            more.style.color = "var(--muted)";
            el.fileList.appendChild(more);
        }
    }

    function summaryText() {
        var total = state.files.reduce(function (sum, item) {
            return sum + (item.file ? item.file.size : item.size);
        }, 0);
        var text = state.files.length + (state.files.length === 1 ? " file · " : " files · ") + formatBytes(total);
        if (state.outputRoot) {
            text += " · replacing originals in \"" + state.outputRoot.name + "\"";
        } else if (state.inplace) {
            text += " · replaces the originals on this PC";
        }
        return text;
    }

    function formatBytes(bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        var units = ["KB", "MB", "GB", "TB"];
        var value = bytes / 1024;
        var index = 0;
        while (value >= 1024 && index < units.length - 1) {
            value /= 1024;
            index++;
        }
        return (value >= 10 ? value.toFixed(0) : value.toFixed(1)) + " " + units[index];
    }

    // -----------------------------------------------------------------
    // Validation
    // -----------------------------------------------------------------

    function validate() {
        var password = el.password.value;
        var message = "";

        if (state.mode === "encrypt") {
            if (password.length > 0 && password.length < MIN_PASSWORD) {
                message = "Password must be at least " + MIN_PASSWORD + " characters long";
            } else if (password.length >= MIN_PASSWORD && el.confirm.value.length > 0 &&
                       password !== el.confirm.value) {
                message = "Passwords do not match";
            }
        }
        el.pwMessage.textContent = message;

        var passwordOk = state.mode === "encrypt"
            ? password.length >= MIN_PASSWORD && password === el.confirm.value
            : password.length >= 1;
        var confirmOk = !state.inplace || el.inplaceConfirm.checked;

        el.runBtn.disabled = state.running || state.files.length === 0 || !passwordOk || !confirmOk;
        refreshRunLabel();
    }

    function refreshRunLabel() {
        if (state.running) {
            return;
        }
        var encrypting = state.mode === "encrypt";
        if (state.inplace) {
            el.runBtn.textContent = encrypting ? "Encrypt & replace files" : "Decrypt & replace files";
        } else {
            el.runBtn.textContent = encrypting ? "Encrypt files" : "Decrypt files";
        }
    }

    // -----------------------------------------------------------------
    // Processing
    // -----------------------------------------------------------------

    function start() {
        if (state.running || el.runBtn.disabled) {
            return;
        }

        if (state.inplace) {
            startInplace();
            return;
        }

        var queue = state.files.slice();
        var totalBytes = queue.reduce(function (sum, item) {
            return sum + item.file.size;
        }, 0) || 1;
        var uploaded = 0;

        state.running = true;
        document.body.classList.add("busy");
        el.runBtn.textContent = state.mode === "encrypt" ? "Encrypting…" : "Decrypting…";
        el.log.textContent = "";
        appendLog(state.outputRoot
            ? "Saving into \"" + state.outputRoot.name + "\" and replacing the originals."
            : "Results will be downloaded individually.");
        el.progressArea.classList.remove("hidden");
        el.downloadArea.classList.add("hidden");
        setProgress(0, "Preparing…");
        validate();

        createJob(queue.length, totalBytes)
            .then(function (jobId) {
                state.jobId = jobId;
                return queue.reduce(function (chain, item, index) {
                    return chain.then(function () {
                        appendLog((state.mode === "encrypt" ? "Encrypting " : "Decrypting ") + item.path);
                        return uploadFile(item, function (loaded) {
                            var percent = Math.min(99, Math.floor(((uploaded + loaded) / totalBytes) * 100));
                            setProgress(percent, "Uploading " + (index + 1) + " of " + queue.length +
                                ": " + item.path);
                        }).then(function (result) {
                            uploaded += item.file.size;
                            appendLog(result.ok ? "Done!" : "Skipped — " + result.message);
                            appendLog("");
                            setProgress(
                                Math.min(99, Math.floor((uploaded / totalBytes) * 100)),
                                "Processed " + (index + 1) + " of " + queue.length + " file(s)"
                            );
                        });
                    });
                }, Promise.resolve());
            })
            .then(function () {
                return fetch("/api/jobs/" + encodeURIComponent(state.jobId) + "/finish", {
                    method: "POST"
                });
            })
            .then(function () {
                return fetch("/api/jobs/" + encodeURIComponent(state.jobId));
            })
            .then(function (response) {
                if (!response.ok) {
                    throw new Error("Could not read the job status");
                }
                return response.json();
            })
            .then(function (status) {
                state.status = status;
                setProgress(100, "Complete");
                appendLog("Finished: " + status.doneFiles + " of " + status.totalFiles + " file(s) processed.");
                if (status.outputs > 0) {
                    el.downloadArea.classList.remove("hidden");
                    el.downloadBtn.disabled = false;
                    el.saveFolderBtn.disabled = false;

                    if (state.outputRoot) {
                        // Folder mode: write the results back into the folder
                        // the user picked and remove the originals.
                        el.downloadBtn.classList.add("hidden");
                        el.saveFolderBtn.classList.add("hidden");
                        return autoSaveToRoot(status);
                    }

                    el.downloadBtn.classList.remove("hidden");
                    el.saveFolderBtn.classList.add("hidden");
                    if (supportsDirectSave()) {
                        el.saveFolderBtn.classList.remove("hidden");
                        el.saveHint.textContent =
                            "Each result downloads individually (allow multiple downloads if " +
                            "asked). Save to folder writes them straight into a folder you choose.";
                        appendLog("Ready: " + status.outputs +
                            " file(s). Download them or save them to a folder.");
                    } else {
                        el.saveHint.textContent =
                            "Each processed file downloads individually to your browser's " +
                            "Downloads folder (allow multiple downloads if asked).";
                        appendLog("Ready: " + status.outputs + " file(s) to download.");
                    }
                    beep();
                } else {
                    appendLog("Nothing could be processed. Check the messages above.");
                }
            })
            .catch(function (error) {
                appendLog("Error: " + (error && error.message ? error.message : error));
                setProgress(0, "Failed");
            })
            .then(function () {
                state.running = false;
                document.body.classList.remove("busy");
                validate();
            });
    }

    function createJob(totalFiles, totalBytes) {
        var url = "/api/jobs?mode=" + encodeURIComponent(state.mode) +
            "&totalFiles=" + totalFiles +
            "&totalBytes=" + totalBytes;
        return fetch(url, {
            method: "POST",
            headers: { "Content-Type": "text/plain; charset=utf-8" },
            body: el.password.value
        }).then(function (response) {
            if (!response.ok) {
                return response.text().then(function (text) {
                    throw new Error(extractError(text));
                });
            }
            return response.json();
        }).then(function (data) {
            return data.id;
        });
    }

    function uploadFile(item, onProgress) {
        return new Promise(function (resolve, reject) {
            var xhr = new XMLHttpRequest();
            xhr.open("PUT", "/api/jobs/" + encodeURIComponent(state.jobId) +
                "/file?path=" + encodeURIComponent(item.path));

            xhr.upload.onprogress = function (event) {
                if (event.lengthComputable && onProgress) {
                    onProgress(event.loaded);
                }
            };

            xhr.onload = function () {
                if (xhr.status >= 200 && xhr.status < 300) {
                    try {
                        resolve(JSON.parse(xhr.responseText));
                    } catch (e) {
                        resolve({ ok: false, message: "Invalid server response" });
                    }
                } else {
                    reject(new Error(extractError(xhr.responseText) || ("HTTP " + xhr.status)));
                }
            };
            xhr.onerror = function () {
                reject(new Error("Network error"));
            };

            xhr.send(item.file);
        });
    }

    function extractError(text) {
        try {
            var parsed = JSON.parse(text);
            return parsed.error || text;
        } catch (e) {
            return text;
        }
    }

    // -----------------------------------------------------------------
    // In-place processing on this PC (native picker on the Java server)
    // -----------------------------------------------------------------

    function readJson(response) {
        return response.text().then(function (text) {
            var data = null;
            if (text) {
                try {
                    data = JSON.parse(text);
                } catch (e) {
                    data = null;
                }
            }
            if (!response.ok) {
                throw new Error((data && data.error) || text || ("HTTP " + response.status));
            }
            return data || {};
        });
    }

    function ensureToken() {
        if (state.token) {
            return Promise.resolve(state.token);
        }
        return fetch("/api/session").then(readJson).then(function (data) {
            state.token = data.token;
            return state.token;
        });
    }

    function serviceHeaders(extra) {
        var headers = extra || {};
        if (state.token) {
            headers["X-FEC-Token"] = state.token;
        }
        return headers;
    }

    function applyInplaceSelection() {
        if (!state.inplace) {
            return;
        }
        var encrypting = state.mode === "encrypt";
        state.files = (state.inplace.files || []).filter(function (item) {
            var isEnc = item.path.toLowerCase().endsWith(".enc");
            return encrypting ? !isEnc : isEnc;
        }).map(function (item) {
            return { path: item.path, size: item.size };
        });
    }

    function clearInplaceSelection() {
        state.inplace = null;
        el.inplaceConfirm.checked = false;
        el.inplaceConfirmRow.classList.add("hidden");
    }

    function pickOnPc(kind) {
        if (state.running) {
            return;
        }

        el.pickFilesBtn.disabled = true;
        el.pickFolderBtn.disabled = true;
        showNotice("Opening a file picker on this PC…", true);

        ensureToken()
            .then(function () {
                return fetch("/api/inplace/pick?kind=" + encodeURIComponent(kind), {
                    method: "POST",
                    headers: serviceHeaders()
                });
            })
            .then(readJson)
            .then(function (data) {
                el.notice.classList.add("hidden");
                if (!data || data.cancelled || !data.id) {
                    return;
                }

                state.inplace = data;
                state.outputRoot = null;
                el.inplaceConfirm.checked = false;
                el.inplaceConfirmRow.classList.remove("hidden");
                applyInplaceSelection();
                resetRunOutput();
                renderFiles();
                validate();

                if (state.files.length === 0) {
                    showNotice("Nothing in that selection matches " +
                        (state.mode === "encrypt"
                            ? "encryption (non-.enc files)"
                            : "decryption (.enc files)") + ".", true);
                } else {
                    showNotice("Selected " + state.files.length + " file(s). Each result is written " +
                        "next to the original, then the original is removed.", true);
                }
            })
            .catch(function (error) {
                el.notice.classList.add("hidden");
                showNotice("Could not open the picker: " + describeError(error), true);
            })
            .then(function () {
                el.pickFilesBtn.disabled = false;
                el.pickFolderBtn.disabled = false;
                validate();
            });
    }

    function startInplace() {
        if (state.running || !state.inplace) {
            return;
        }

        var selectionId = state.inplace.id;
        var mode = state.mode;
        var encrypting = mode === "encrypt";

        state.running = true;
        document.body.classList.add("busy");
        el.runBtn.textContent = encrypting ? "Encrypting…" : "Decrypting…";
        el.log.textContent = "";
        appendLog("Processing on this PC. Each result is written next to the original, then the original is removed.");
        el.progressArea.classList.remove("hidden");
        el.downloadArea.classList.add("hidden");
        setProgress(0, "Starting…");
        validate();

        ensureToken()
            .then(function () {
                return fetch("/api/inplace/" + encodeURIComponent(selectionId) +
                    "/run?mode=" + encodeURIComponent(mode), {
                        method: "POST",
                        headers: serviceHeaders({ "Content-Type": "text/plain; charset=utf-8" }),
                        body: el.password.value
                    });
            })
            .then(readJson)
            .then(function (started) {
                if (!started || !started.runId) {
                    appendLog("Nothing in this selection matches the current mode.");
                    setProgress(100, "Nothing to do");
                    return null;
                }
                return pollInplace(started.runId);
            })
            .then(function (run) {
                if (run) {
                    finishInplace(run);
                }
            })
            .catch(function (error) {
                appendLog("Error: " + (error && error.message ? error.message : error));
                setProgress(0, "Failed");
            })
            .then(function () {
                state.running = false;
                document.body.classList.remove("busy");
                validate();
            });
    }

    function pollInplace(runId) {
        return new Promise(function (resolve, reject) {
            var shown = 0;
            var lastError = null;

            function tick() {
                fetch("/api/inplace/runs/" + encodeURIComponent(runId), {
                    headers: serviceHeaders()
                })
                    .then(readJson)
                    .then(function (run) {
                        var results = run.results || [];
                        for (; shown < results.length; shown++) {
                            var result = results[shown];
                            if (result.ok) {
                                var arrow = result.output
                                    ? shortPath(result.path) + " → " + shortPath(result.output)
                                    : shortPath(result.path);
                                appendLog(arrow + " — " + result.message);
                                if (result.removed) {
                                    appendLog("Removed original " + shortPath(result.path));
                                }
                            } else {
                                appendLog(shortPath(result.path) + " — " + result.message);
                            }
                            appendLog("");
                        }

                        var percent = run.total
                            ? Math.min(99, Math.floor((run.done / run.total) * 100))
                            : 0;
                        setProgress(percent, "Processed " + run.done + " of " + run.total + " file(s)");

                        if (run.error) {
                            lastError = run.error;
                        }
                        if (run.finished) {
                            if (lastError) {
                                reject(new Error(lastError));
                            } else {
                                resolve(run);
                            }
                            return;
                        }
                        setTimeout(tick, 300);
                    })
                    .catch(reject);
            }

            tick();
        });
    }

    function finishInplace(run) {
        var results = run.results || [];
        var replaced = results.filter(function (result) {
            return result.removed;
        }).length;
        var failed = results.filter(function (result) {
            return !result.ok;
        }).length;
        var kept = results.filter(function (result) {
            return result.ok && !result.removed;
        }).length;

        setProgress(100, "Complete");
        appendLog("Finished: " + results.length + " file(s) processed, " + replaced +
            " original(s) replaced" +
            (kept ? ", " + kept + " output(s) kept because the original could not be removed" : "") +
            (failed ? ", " + failed + " skipped or failed" : "") + ".");

        if (failed > 0 || kept > 0) {
            showNotice("Some files were not replaced. Check the log for details.", true);
        } else {
            showNotice("Done. " + replaced + " original(s) were replaced.", false);
        }

        // The server selection now points at files that may no longer exist,
        // so require a fresh pick before the next run.
        clearInplaceSelection();
        state.files = [];
        state.outputRoot = null;
        renderFiles();

        el.downloadArea.classList.remove("hidden");
        el.downloadBtn.classList.add("hidden");
        el.saveFolderBtn.classList.add("hidden");
        el.newRunBtn.classList.remove("hidden");
        el.saveHint.textContent = replaced + " file(s) written in place; " +
            results.length + " file(s) processed.";
        beep();
    }

    function shortPath(path) {
        var value = String(path);
        var parts = value.split(/[\\/]/);
        if (parts.length <= 2) {
            return value;
        }
        return parts.slice(-2).join("/");
    }

    // -----------------------------------------------------------------
    // Direct downloads
    // -----------------------------------------------------------------

    function successfulOutputs(status) {
        return (status.results || []).filter(function (result) {
            return result.ok && result.output;
        });
    }

    function downloadFiles() {
        if (state.running || !state.jobId || !state.status) {
            return;
        }

        var outputs = successfulOutputs(state.status);
        if (outputs.length === 0) {
            return;
        }

        var jobId = state.jobId;
        appendLog("Downloading " + outputs.length + " file(s)…");

        outputs.forEach(function (result, index) {
            var trigger = function () {
                var link = document.createElement("a");
                link.href = "/api/jobs/" + encodeURIComponent(jobId) +
                    "/file?path=" + encodeURIComponent(result.output);
                link.download = result.output.split("/").pop();
                link.style.display = "none";
                document.body.appendChild(link);
                link.click();
                document.body.removeChild(link);
            };

            if (index === 0) {
                trigger();
            } else {
                // A small gap keeps browsers from merging or dropping the saves.
                setTimeout(trigger, index * 400);
            }
        });
    }

    // -----------------------------------------------------------------
    // Direct save (File System Access API, Chrome/Edge)
    // -----------------------------------------------------------------

    function supportsDirectSave() {
        return typeof window.showDirectoryPicker === "function";
    }

    async function saveToFolder() {
        if (state.running || !state.jobId || !state.status) {
            return;
        }
        if (!supportsDirectSave()) {
            showNotice("This browser cannot write to a folder. Use Download files instead.");
            return;
        }

        var outputs = successfulOutputs(state.status);
        if (outputs.length === 0) {
            return;
        }

        var directory;
        try {
            directory = await window.showDirectoryPicker({ mode: "readwrite" });
        } catch (error) {
            if (error && error.name === "AbortError") {
                return;
            }
            appendLog("Could not open the folder: " + describeError(error));
            return;
        }

        state.running = true;
        document.body.classList.add("busy");
        el.saveFolderBtn.disabled = true;

        try {
            var outcome = await saveOutputsTo(directory, outputs);
            appendLog("");
            appendLog("Saved " + outcome.saved + " file(s) into \"" + directory.name + "\".");
            setProgress(100, "Saved to " + directory.name);
            beep();
        } catch (error) {
            appendLog("Error while saving: " + describeError(error));
            setProgress(100, "Saving stopped");
        } finally {
            state.running = false;
            document.body.classList.remove("busy");
            el.saveFolderBtn.disabled = false;
            validate();
        }
    }

    // Folder selections write their results into the folder the user picked
    // and replace the selected originals, like the desktop app.
    async function autoSaveToRoot(status) {
        var root = state.outputRoot;
        var outputs = successfulOutputs(status);
        if (!root || outputs.length === 0) {
            return;
        }

        el.saveHint.textContent = "Please keep this tab open while the results are saved into \"" +
            root.name + "\".";
        appendLog("Saving results into \"" + root.name + "\" and replacing the originals…");

        try {
            var outcome = await saveOutputsTo(root, outputs, true);
            appendLog("");
            appendLog("Saved " + outcome.saved + " file(s) into \"" + root.name + "\" and replaced " +
                outcome.replaced + " original file(s).");
            el.saveHint.textContent = "Saved " + outcome.saved + " file(s) into \"" + root.name +
                "\" and replaced " + outcome.replaced + " original file(s).";

            // The replaced files no longer exist, so drop them from the list.
            var removed = new Set(outcome.replacedPaths);
            state.files = state.files.filter(function (item) {
                return !removed.has(item.path);
            });
            renderFiles();
            validate();

            setProgress(100, "Saved into " + root.name);
            beep();
        } catch (error) {
            appendLog("Error while saving: " + describeError(error));
            el.saveHint.textContent = "Some files could not be saved into \"" +
                root.name + "\". Try Save to folder… or Download files.";
            showSaveFallback();
            setProgress(100, "Saving stopped");
        }
    }

    function showSaveFallback() {
        el.downloadBtn.classList.remove("hidden");
        el.saveFolderBtn.classList.remove("hidden");
        el.saveFolderBtn.disabled = false;
    }

    async function saveOutputsTo(directory, outputs, replaceSources) {
        var saved = 0;
        var replaced = 0;
        var replacedPaths = [];
        var total = outputs.length;

        for (var i = 0; i < outputs.length; i++) {
            var result = outputs[i];
            var target = relativeToChosenFolder(directory, result.output);
            setProgress(Math.floor((saved / total) * 100),
                "Saving " + (i + 1) + " of " + total + ": " + target);

            var response = await fetch(
                "/api/jobs/" + encodeURIComponent(state.jobId) +
                "/file?path=" + encodeURIComponent(result.output));
            if (!response.ok) {
                throw new Error("Could not read " + result.output + " (HTTP " + response.status + ")");
            }
            var blob = await response.blob();
            await writeIntoDirectory(directory, target, blob);

            saved++;
            appendLog("Saved " + target);

            if (replaceSources) {
                var source = relativeToChosenFolder(directory, result.path);
                try {
                    await removeFromDirectory(directory, source);
                    replaced++;
                    replacedPaths.push(result.path);
                    appendLog("Removed original " + source);
                } catch (error) {
                    // Keep going: never lose the processed result because the
                    // original could not be removed.
                    appendLog("Warning: could not remove " + source + " (" +
                        describeError(error) + ")");
                }
            }

            setProgress(Math.floor((saved / total) * 100),
                "Saved " + saved + " of " + total + " file(s)");
        }

        return { saved: saved, replaced: replaced, replacedPaths: replacedPaths };
    }

    function relativeToChosenFolder(directory, outputPath) {
        var segments = outputPath.split("/");
        // Folder selections include the picked folder's name. If the user saves
        // into that same folder, drop the duplicated top level.
        if (segments.length > 1 &&
            segments[0].toLowerCase() === directory.name.toLowerCase()) {
            return segments.slice(1).join("/");
        }
        return outputPath;
    }

    async function writeIntoDirectory(root, relativePath, blob) {
        var segments = relativePath.split("/").filter(function (part) {
            return part.length > 0;
        });
        var name = segments.pop();
        if (!name) {
            throw new Error("Invalid output file name");
        }

        var directory = root;
        for (var i = 0; i < segments.length; i++) {
            directory = await directory.getDirectoryHandle(segments[i], { create: true });
        }

        var handle = await directory.getFileHandle(name, { create: true });
        var writable = await handle.createWritable();
        try {
            await writable.write(blob);
        } finally {
            await writable.close();
        }
    }

    async function removeFromDirectory(root, relativePath) {
        var segments = relativePath.split("/").filter(function (part) {
            return part.length > 0;
        });
        var name = segments.pop();
        if (!name) {
            throw new Error("Invalid source file name");
        }

        var directory = root;
        for (var i = 0; i < segments.length; i++) {
            directory = await directory.getDirectoryHandle(segments[i]);
        }
        await directory.removeEntry(name);
    }

    function describeError(error) {
        if (!error) {
            return "Unknown error";
        }
        if (error.name === "NotAllowedError") {
            return "permission was denied";
        }
        if (error.name === "SecurityError") {
            return "the browser blocked access to that folder";
        }
        return error.message || String(error);
    }

    // -----------------------------------------------------------------
    // UI helpers
    // -----------------------------------------------------------------

    function setProgress(percent, label) {
        el.barFill.style.width = percent + "%";
        el.progressPercent.textContent = percent + "%";
        el.progressLabel.textContent = label;
    }

    function appendLog(line) {
        el.log.textContent += line + "\n";
        el.log.scrollTop = el.log.scrollHeight;
    }

    function showNotice(text, sticky) {
        el.notice.textContent = text;
        el.notice.classList.remove("hidden");
        clearTimeout(showNotice.timer);
        if (!sticky) {
            showNotice.timer = setTimeout(function () {
                el.notice.classList.add("hidden");
            }, 6000);
        }
    }

    function beep() {
        try {
            var Audio = window.AudioContext || window.webkitAudioContext;
            if (!Audio) {
                return;
            }
            var context = new Audio();
            var oscillator = context.createOscillator();
            var gain = context.createGain();
            oscillator.connect(gain);
            gain.connect(context.destination);
            oscillator.frequency.value = 880;
            gain.gain.setValueAtTime(0.0001, context.currentTime);
            gain.gain.exponentialRampToValueAtTime(0.08, context.currentTime + 0.01);
            gain.gain.exponentialRampToValueAtTime(0.0001, context.currentTime + 0.18);
            oscillator.start();
            oscillator.stop(context.currentTime + 0.2);
        } catch (ignored) {
            // sound is a nice-to-have
        }
    }

    function resetRunOutput() {
        if (state.jobId && !state.running) {
            fetch("/api/jobs/" + encodeURIComponent(state.jobId), { method: "DELETE" }).catch(function () {});
            state.jobId = null;
        }
        state.status = null;
        el.progressArea.classList.add("hidden");
        el.downloadArea.classList.add("hidden");
        el.saveFolderBtn.classList.add("hidden");
        el.saveFolderBtn.disabled = false;
        el.log.textContent = "";
        el.barFill.style.width = "0%";
        el.progressPercent.textContent = "0%";
    }

    function startOver() {
        if (state.running) {
            return;
        }
        resetRunOutput();
        clearInplaceSelection();
        state.files = [];
        state.outputRoot = null;
        el.password.value = "";
        el.confirm.value = "";
        el.notice.classList.add("hidden");
        renderFiles();
        validate();
    }

    // -----------------------------------------------------------------
    // Events
    // -----------------------------------------------------------------

    el.tabEncrypt.addEventListener("click", function () {
        setMode("encrypt");
    });
    el.tabDecrypt.addEventListener("click", function () {
        setMode("decrypt");
    });

    el.fileInput.addEventListener("change", function () {
        clearInplaceSelection();
        state.outputRoot = null;
        el.notice.classList.add("hidden");
        addFiles(el.fileInput.files);
        el.fileInput.value = "";
    });

    el.pickFilesBtn.addEventListener("click", function () {
        pickOnPc("files");
    });
    el.pickFolderBtn.addEventListener("click", function () {
        pickOnPc("folder");
    });
    el.inplaceConfirm.addEventListener("change", validate);

    el.clearBtn.addEventListener("click", function () {
        clearInplaceSelection();
        state.files = [];
        state.outputRoot = null;
        el.notice.classList.add("hidden");
        renderFiles();
        validate();
    });

    el.password.addEventListener("input", validate);
    el.confirm.addEventListener("input", validate);

    el.togglePw.addEventListener("click", function () {
        var showing = el.password.type === "text";
        el.password.type = showing ? "password" : "text";
        el.confirm.type = showing ? "password" : "text";
        el.togglePw.textContent = showing ? "Show" : "Hide";
        el.password.focus();
    });

    el.runBtn.addEventListener("click", start);
    el.downloadBtn.addEventListener("click", downloadFiles);
    el.saveFolderBtn.addEventListener("click", saveToFolder);
    el.newRunBtn.addEventListener("click", startOver);

    el.password.addEventListener("keydown", function (event) {
        if (event.key === "Enter" && !el.runBtn.disabled) {
            start();
        }
    });
    el.confirm.addEventListener("keydown", function (event) {
        if (event.key === "Enter" && !el.runBtn.disabled) {
            start();
        }
    });

    ["dragenter", "dragover"].forEach(function (name) {
        el.dropzone.addEventListener(name, function (event) {
            event.preventDefault();
            event.stopPropagation();
            el.dropzone.classList.add("dragover");
        });
    });
    ["dragleave", "drop"].forEach(function (name) {
        el.dropzone.addEventListener(name, function (event) {
            event.preventDefault();
            event.stopPropagation();
            el.dropzone.classList.remove("dragover");
        });
    });
    el.dropzone.addEventListener("drop", function (event) {
        if (event.dataTransfer && event.dataTransfer.files && event.dataTransfer.files.length) {
            clearInplaceSelection();
            state.outputRoot = null;
            el.notice.classList.add("hidden");
            addFiles(event.dataTransfer.files);
        }
    });

    // Fetch the per-run token used by the "Process on this PC" endpoints.
    ensureToken().catch(function () {
        // Browser uploads still work if the token cannot be fetched.
    });

    renderFiles();
    validate();

    if (!supportsDirectSave()) {
        el.modeHint.textContent += " Use Process on this PC for in-place replacement; browser uploads only download results.";
        showNotice("Use Process on this PC to replace the originals in place. This browser cannot write into folders from an upload.", true);
    }
})();
