Do you wish to convert your music to a form in which others cannot listen it? 
Do you wish to convert your movies to a form in which others cannot watch them? 
Do you wish to convert your documents to a form in which others cannot read them? 
Do you wish to convert your executable files to a form in which others cannot execute them?

If your answer to any of the above questions is  "YES"  then this software is definitely for you. 

With this software you can perform ENCRYPTION and encrypt your video files, audio files, text files, executable files, pdf, or any other file of your choice. 
This way, without your password, files such as movies,music, pdf, documents, images, etc. won't open. Executable files will no longer be in a state to be executed. 

Would you like to have your encrypted files back in the form they used to be?

Don't worry. It is also other way around. With the password you had used for encryption you can perform DECRYPTION and convert your files back to their original form.
Moreover, the application does NOT store your passwords.  Instead it uses SHA-512 hashing algorithm to verify the password.

Demonstration of the application available at: https://youtu.be/rt5jLN4jJ_U

---

## Run it in your browser (localhost)

The desktop app is unchanged. A local web version is included so the same
encryption/decryption can be used from a browser.

### Quick start

1. Install Java 8 or newer (JDK 21 is fine).
2. Double-click **`run-web.bat`** on Windows, or run **`./run-web.sh`** on macOS/Linux.
3. The server prints `http://localhost:8080` and opens a browser for you. If it does not, visit that address yourself. Any browser works.

On the page, use **Process on this PC** → **Select files…** or **Select folder…**.
A normal file picker opens on your computer. Choose **Encrypt** or **Decrypt**,
enter the password, tick the confirmation box, and click the run button. Each
result is written next to the original and then the original is removed — exactly
like the desktop app, with no downloads. This works in Firefox, Chrome, Edge and
Safari alike.

The browser-upload flow is still available below the divider: choose files,
enter the password, and run. Use **Download files** to save each result
individually.

### How it works

- **Process on this PC** asks the local Java server to open a native file/folder
  picker. The server reads and writes those files directly; the browser never
  sends a path and never uploads the file.
- Each output is written to a temporary sibling first, then atomically renamed
  into place, and only then is the original deleted. A crash or error never
  leaves you without both the original and a valid result.
- If an original cannot be removed (locked, read-only), the result is kept, both
  files remain, and the log says why. Decrypting with the wrong password writes
  nothing and removes nothing.
- The in-place endpoints require a random per-server token plus a loopback
  `Host`/`Origin` check, so other websites cannot drive them.
- The browser-upload flow still streams files to a server bound to
  `127.0.0.1` only and processes them with the **same on-disk format as the
  desktop app**, so files remain interchangeable between the two.
- Browser uploads download each result individually and never touch your
  originals.
- Temporary uploads are deleted after processing, and unused job folders are
  removed after 30 minutes.
- No external dependencies: the server uses only the JDK's built-in
  `com.sun.net.httpserver` and Swing file chooser.

> **Process on this PC replaces your selected files.** Results are written next
> to each original, then the original is removed. If removing an original fails,
> the result is kept and both files remain; the log says so. **Download files**
> and **Save to folder…** never touch your originals.

### Manual start

```bash
javac -encoding UTF-8 -d out src/web/FileCipher.java src/web/WebServer.java
java -cp out web.WebServer
```

Options:

```bash
java -cp out web.WebServer --port 9090      # different port
java -Dopen=false -cp out web.WebServer     # don't open a browser
java -Dwebapp.dir=/path/to/webapp -cp out web.WebServer
```

The `webapp/` folder contains the HTML, CSS and JavaScript for the UI; the
`src/web/` folder contains the server and cipher. The NetBeans project still
builds the original Swing app (`gui.Main`) as before.

### Legacy format note

For compatibility, the web version reproduces the desktop app's exact file
format. That format has a bug: the desktop loop never increments its key
counter, so the file *content* is shifted by only the first character of the
password (the full password is still hashed into the 128-byte header). The web
version intentionally matches this so old files keep working.

## Security

This is a learning/demo project, not a secure encryption tool. The content
cipher is a single-byte shift and the unsalted password hash is stored in the
file header, so known plaintext reveals the key and the header can be
brute-forced offline. Do not use it to protect sensitive data. For real
encryption use a tool such as VeraCrypt, GnuPG or `age`.
