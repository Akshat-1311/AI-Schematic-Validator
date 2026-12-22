# First-Time Setup Guide

This guide walks through setting up and running the **PROMIS vs EPLAN Schematic Validator** from scratch on Windows, assuming you have only installed **Git** and **VS Code**.

> **No VS Code Copilot setup is required.** You do **not** need to install the GitHub Copilot extension in VS Code or sign in to Copilot CLI. Authentication happens directly in your browser using **Sign in with GitHub**.

---

## Before you begin

Make sure you have:
- **Git** and **VS Code** installed on Windows 10/11 (64-bit)
- Your company **GitHub account** with an active **GitHub Copilot** license

*(No GitHub OAuth setup, Client ID, or Client Secret is needed — the public Device Flow Client ID is already pre-configured in the project.)*

---

## One-time setup (do this once per PC)

### Step 1 — Clone the project and open it in VS Code

1. Open **VS Code**.
2. Open the integrated terminal: press `` Ctrl+` `` (or go to **Terminal → New Terminal**).
3. Run the following commands in the PowerShell terminal to clone the project into a simple folder path (avoid spaces or special characters):
   ```powershell
   mkdir C:\Projects -Force
   cd C:\Projects
   git clone https://github.com/Akshat-1311/AI-Schematic-Validator.git GrokSchematicPilot
   ```
4. In VS Code, click **File → Open Folder…** and select `C:\Projects\GrokSchematicPilot`.

---

### Step 2 — Install Java (JDK 17 or later)

1. Download the **Windows x64 `.msi` installer** for **Eclipse Temurin JDK 17 (or newer, e.g. JDK 21/25)** from:
   https://adoptium.net/
2. Run the installer. On the **Custom Setup** screen, make sure both of these options are enabled:
   - **Add to PATH**
   - **Set JAVA_HOME variable**
3. Close and reopen VS Code (or open a **new** PowerShell terminal) and verify:
   ```powershell
   java -version
   ```
   You should see version `17` or higher.

---

### Step 3 — Install Apache Maven

1. Download the **Binary zip archive** (`apache-maven-3.x.x-bin.zip`) from:
   https://maven.apache.org/download.cgi
2. Unzip it to a simple folder, for example:
   `C:\Tools\apache-maven-3.9.9`
3. Add Maven's `bin` folder to your Windows **Path**:
   - Press the **Windows** key, search for **Edit environment variables for your account**, and open it.
   - Under **User variables**, select **Path** → click **Edit** → click **New**.
   - Paste `C:\Tools\apache-maven-3.9.9\bin` (adjust to match the folder name you extracted).
   - Click **OK** on all windows.
4. Close and reopen VS Code, open a new terminal, and verify:
   ```powershell
   mvn -v
   ```
   You should see Apache Maven `3.9+` and Java `17+`.

---

### Step 4 — Download dependencies and build the project

In VS Code's terminal inside `C:\Projects\GrokSchematicPilot`, run:

```powershell
mvn compile
```

The first run downloads the required Java libraries (including the GitHub Copilot SDK and PDFBox) and must finish with:

```text
BUILD SUCCESS
```

> **Corporate network / proxy note:** If Maven cannot reach Maven Central, configure your proxy in `%USERPROFILE%\.m2\settings.xml`. See https://maven.apache.org/guides/mini/guide-proxies.html.

---

## First run — Start the app and sign in

### Step 5 — Start the web server

In VS Code's PowerShell terminal (inside `C:\Projects\GrokSchematicPilot`), run:

```powershell
mvn compile exec:java "-Dexec.mainClass=com.example.schematic.WebServer"
```

Wait until you see:

```text
=== PROMIS vs EPLAN Schematic Validator — Web ===
...
OAuth   : Device Flow configured (Client ID set; no Client Secret required)
Open    : http://127.0.0.1:8080/
Press Ctrl+C to stop.
```

---

### Step 6 — Sign in with GitHub in your browser (Device Flow)

1. Open **`http://127.0.0.1:8080/`** in your browser (Edge or Chrome).
2. Click **Sign in with GitHub**.
3. An **8-character code** (for example `ABCD-1234`) will appear on the page.
4. Click **Open GitHub** (this copies the code automatically and opens `https://github.com/login/device` in a new tab).
5. Sign in with **your own company GitHub account**, paste the code, and click **Continue**.
6. On the GitHub authorization screen, click the green **Authorize** button:
   - You will see the app publisher name (for example `Electrical Schematic validator by Akshat-1311`) followed by **`wants to access your <your-username> account`**.
   - This is self-service on your own laptop — clicking **Authorize** immediately grants access using **your own** GitHub account and **your own** Copilot credits (no approval from the app creator is needed).
7. Switch back to the `http://127.0.0.1:8080/` tab — it logs you in automatically:
   - Your GitHub username and **your own Premium credits** bar appear in the header.
   - Your login session is saved encrypted on disk (`auth-sessions.json`), so you stay signed in even after stopping and restarting the server.
   - Use the **Sign out** button beside the top-right menu whenever you want to switch accounts.

---

### Step 7 — Compare schematics

1. Click (or drag and drop) **Upload Promis** to select the original PROMIS PDF.
2. Click (or drag and drop) **Upload Eplan** to select the migrated EPLAN PDF.
3. Click **Compare**.
4. Review the **Diagram mapping** section and the formatted Markdown output in **Comparison result**.
5. Optional:
   - Click the top-right **☰ menu → Choose model** to switch Copilot models.
   - Click **☰ menu → Edit System Prompt** to customize the comparison instructions.
   - Use the **User prompt** box below the result to ask follow-up questions.
6. When finished, press **`Ctrl+C`** in the VS Code terminal to stop the server.

---

## Subsequent runs (after first-time setup)

Once Steps 1–4 are complete, starting the app takes two quick steps:

1. Open `C:\Projects\GrokSchematicPilot` in VS Code, open a PowerShell terminal, and run:
   ```powershell
   mvn exec:java "-Dexec.mainClass=com.example.schematic.WebServer"
   ```
2. Open **`http://127.0.0.1:8080/`** — because your session is saved locally, you will go straight into the app without needing to sign in again.

---

## One-time App Maintainer Setup: GitHub OAuth App (Device Flow)

Only one person needs to do this once (engineers never do this):

1. In GitHub, go to **Settings → Developer settings → OAuth Apps → New OAuth App** (can later be transferred to the company GitHub Organization if desired).
2. Fill in:
   - **Application name:** `PROMIS vs EPLAN Schematic Validator`
   - **Homepage URL:** `http://127.0.0.1:8080/`
   - **Authorization callback URL:** `http://127.0.0.1:8080/auth/callback`
   - Check **Enable Device Flow**.
3. Click **Register application** and copy the public **Client ID** (you do **not** need a Client Secret).
4. Set `DEFAULT_GITHUB_CLIENT_ID` in `src/main/java/com/example/schematic/WebServer.java` to that public Client ID (or share it for `GITHUB_CLIENT_ID`).

---

## Troubleshooting

| Issue | Fix |
|---|---|
| `java` or `mvn` is not recognized | Close and reopen VS Code after installing so the new `Path` takes effect. Double-check `JAVA_HOME` and Maven's `bin` folder in your user `Path`. |
| `Address already in use` on port `8080` | Start on another port: `mvn exec:java "-Dexec.mainClass=com.example.schematic.WebServer" "-Dexec.args=--port 9090"` and open `http://127.0.0.1:9090/`. |
| Login page says `GitHub OAuth is not configured` | Set `DEFAULT_GITHUB_CLIENT_ID` in `WebServer.java` or set `$env:GITHUB_CLIENT_ID="..."` before starting the server. |
| Device login fails to start | Confirm **Enable Device Flow** is checked in the GitHub OAuth App settings. |
| Signed in, but models or credits fail to load | Confirm your GitHub account has an active Copilot license assigned by your organization and that org policies allow the selected model. |
| Need to switch GitHub accounts | Click **Sign out** beside the top-right menu, then click **Sign in with GitHub**. |

---

## Server proxy

Complete these two steps once per PC when running on the company network / VPN:

### 1. Configure Maven proxy (`settings.xml`)

1. Open File Explorer and navigate to `C:\Users\<your-username>\.m2\` (create the `.m2` folder if it does not exist).
2. Create (or edit) a file named `settings.xml` inside that folder and paste the following content:

```xml
<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"
          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.0.0 https://maven.apache.org/xsd/settings-1.0.0.xsd">
  <proxies>
    <proxy>
      <id>company-https-proxy</id>
      <active>true</active>
      <protocol>https</protocol>
      <host>proxy.corp.geaag.com</host>
      <port>8080</port>
      <nonProxyHosts>localhost|127.0.0.1|*.corp.geaag.com</nonProxyHosts>
    </proxy>
    <proxy>
      <id>company-http-proxy</id>
      <active>true</active>
      <protocol>http</protocol>
      <host>proxy.corp.geaag.com</host>
      <port>8080</port>
      <nonProxyHosts>localhost|127.0.0.1|*.corp.geaag.com</nonProxyHosts>
    </proxy>
  </proxies>
</settings>
```

3. Save the file.

### 2. Add Windows User Environment Variables

1. Press the **Windows** key, search for **Edit environment variables for your account**, and open it.
2. Under **User variables**, click **New…** to add each of the following 4 variables:

| Variable name | Variable value |
|---|---|
| `HTTP_PROXY` | `http://proxy.corp.geaag.com:8080` |
| `HTTPS_PROXY` | `http://proxy.corp.geaag.com:8080` |
| `NO_PROXY` | `localhost,127.0.0.1,.corp.geaag.com` |
| `JAVA_TOOL_OPTIONS` | `-Dhttp.proxyHost=proxy.corp.geaag.com -Dhttp.proxyPort=8080 -Dhttps.proxyHost=proxy.corp.geaag.com -Dhttps.proxyPort=8080 -Dhttp.nonProxyHosts=localhost\|127.0.0.1\|*.corp.geaag.com -Djavax.net.ssl.trustStoreType=Windows-ROOT` |

*(Note: in the Windows dialog, do **not** put a backslash before `|` in `JAVA_TOOL_OPTIONS` — enter `localhost|127.0.0.1|*.corp.geaag.com` directly.)*

3. Click **OK** on all windows to save.
4. **Close and reopen VS Code** (and any open terminals) so the new environment variables take effect.

> **Tip:**
> - For faster daily startup once dependencies are downloaded, you can run Maven in offline mode: `mvn -o compile exec:java "-Dexec.mainClass=com.example.schematic.WebServer"`.
> - If you later switch to a personal network (off company VPN), temporarily set `<active>false</active>` in `settings.xml` and remove `HTTP_PROXY`, `HTTPS_PROXY`, and `JAVA_TOOL_OPTIONS` from your User environment variables.
