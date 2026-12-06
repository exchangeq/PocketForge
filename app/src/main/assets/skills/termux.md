# termux.md · Termux 桥接与 SSH 加密

> 目标：让 App 连上手机里的 Termux，借它的 shell 跑构建、跑脚本、看环境、克隆仓库。
> App 不直接起本地 shell，只走 SSH 客户端（JSch）→ Termux 自带 sshd（默认 `127.0.0.1:8022`）。

## 1. 架构与加密分层

SSH-2 协议在握手时协商各层算法：

| 层 | 作用 | 典型算法（现代默认） |
| --- | --- | --- |
| 密钥交换 KEX | 协商会话密钥 | `curve25519-sha256`（首选）、`ecdh-sha2-nistp256` |
| 主机密钥 | 证明“对面真是这台机器” | `ssh-ed25519`、`rsa-sha2-256` |
| 对称加密 | 传数据 | `chacha20-poly1305@openssh.com`、`aes256-gcm@openssh.com`、`aes128-ctr` |
| 完整性 MAC | 防篡改 | `hmac-sha2-256`（AEAD 套件自带认证，不再单列） |
| 用户认证 | 证明“你是你” | `publickey`（ed25519）、`password`、`keyboard-interactive` |

要点：

- 非对称只用于握手和认证，真正传数据用协商出的对称密钥（快）。
- 指纹是主机公钥的 SHA-256，形如 `SHA256:xxxxxxxx`。首次连接记录（TOFU），之后指纹变了就拒绝连接——这是防中间人关键。
- 私钥认证比密码更安全；私钥务必带口令（passphrase）。
- SSH 本身已加密，不需要再套一层明文 HTTP。

## 2. 两种连接模式

### 2.1 本机回环（同一台手机，默认）

App 和 Termux 都在本机，走 `127.0.0.1`，不经过无线局域网，最稳：

| 字段 | 值 |
| --- | --- |
| 主机 | `127.0.0.1` |
| 端口 | `8022` |
| 用户 | Termux 内 `whoami`（形如 `u0_a123`） |

### 2.2 局域网（连另一台设备，或本机走 WiFi 地址）

Termux sshd 监听在 `0.0.0.0:8022` 时，可用设备局域网 IP 连接：

```bash
# Termux 里查本机 IP
ifconfig wlan0          # 或 ip addr show wlan0
```

App 侧主机填该局域网 IP（如 `192.168.1.23`），端口 `8022`。注意：

- 跨设备连接要在同一 WiFi/网段；手机 AP 隔离可能导致互不可达。
- 局域网内仍走 SSH 加密，但不要把 sshd 暴露到公网。
- 换网络后 IP 可能变，连接失败先核对当前 IP。

## 3. 三种认证方式（都已适配）

### 3.1 密码认证（最简单）

Termux 侧：

```bash
pkg update && pkg install openssh
passwd                  # 设置 Termux 登录密码
sshd                    # 启动 sshd，默认监听 8022
whoami                  # 取用户名填到 App
```

App 侧：认证方式选「密码」，填用户名、密码。客户端同时允许 `password` 与 `keyboard-interactive` 两种编排，覆盖不同 sshd 配置。

### 3.2 私钥认证（推荐，免密且更安全）

Termux 侧生成并登记公钥：

```bash
pkg install openssh
ssh-keygen -t ed25519 -C pocketforge     # 一路回车，可设口令
mkdir -p ~/.ssh && chmod 700 ~/.ssh
cat ~/.ssh/id_ed25519.pub >> ~/.ssh/authorized_keys
chmod 600 ~/.ssh/authorized_keys
```

App 侧：认证方式选「私钥」，把 `~/.ssh/id_ed25519` 全文（含 `-----BEGIN-----` / `-----END-----`）贴进私钥框；有口令填口令。

> 私钥是敏感凭据：只填进 App 加密配置，不写进项目文件、不进提交记录、不贴进对话。

### 3.3 keyboard-interactive

部分 sshd 用交互式挑战响应；客户端已注册键盘交互回调，凭据与密码认证同源，无需额外配置。

## 4. 保活、复用与自愈（客户端已实现）

- **连接池复用**：一条 Session 复用 90 秒，连续命令不再反复握手；复用前先发 keepalive 探活，死掉的会话直接丢弃重建，避免拿到“半开连接”。
- **心跳**：`ServerAliveInterval` 10s、`ServerAliveCountMax` 6，锁屏 / 切后台 / 弱网时不会被静默掐断。
- **压缩与低延迟**：zlib 双向压缩；`TCPNoDelay` 降低小包延迟。
- **失败自愈**：连接 / 通道失败按 0.4s / 0.8s / 1.2s 退避重试 3 次；坏 Session 立刻丢弃；超时只掐断当前通道，不污染缓存连接。
- **超时边界**：连接 8s、套接字 20s、通道连接 6s；命令执行超时默认 30s，可在 5–120s 间调整。

## 5. Termux 侧保活与开机自启

手机重启或 Termux 被系统清理后，sshd 不会自己起来：

1. **电池白名单**：系统设置 → 应用 → Termux → 电池/耗电 → 不限制后台；给 Termux 通知与后台运行权限。
2. **开机自启 sshd**：装 `Termux:Boot`，在其 `~/.termux/boot/` 下放启动脚本：

   ```bash
   # ~/.termux/boot/start-sshd
   #!/data/data/com.termux/files/usr/bin/sh
   sshd
   ```

   ```bash
   chmod +x ~/.termux/boot/start-sshd
   ```

3. **常驻**：需要长时间挂着 sshd 时，保持 Termux 进程存活；必要时在 Termux 里跑一个前台占位任务。
4. App 侧后台常驻：设置页开启「后台常驻」，配合电池优化白名单（见 `remote-update.md` 与 App 保活服务）。

## 6. 命令红线（即使开了 allowShell 也拦截）

下列片段一律不发给 shell：

- `rm -rf /`、`rm -rf /*`、`rm -fr /`、`mkfs*`、`dd if=/dev/zero of=/dev/*`
- `reboot`、`shutdown`、`mount -o remount`、`chmod -R 777 /`
- `su`、`sudo`、`pm uninstall`、`pm clear`、把输出重定向进 `/system`
- fork bomb `:(){ :|:& };:`

工作边界：命令默认 `cd ~`，只在 Termux 自己的目录里操作；要碰外部存储用 `~/storage` 软链，别直接写 `/storage/emulated/0/Android/data`。

## 7. 错误矩阵与排障顺序

| 现象 / 报错 | 大概率原因 | 正确处理 |
| --- | --- | --- |
| 连接被拒绝（Connection refused） | sshd 没起、端口不对 | Termux 里 `sshd`；核对端口 8022；`ps -ef | grep sshd` |
| 连接超时 / timed out | 主机不可达、IP 变了、sshd 未监听 | 核对主机/IP；本机用 `127.0.0.1`；局域网重查 wlan0 IP |
| 主机无法解析（UnknownHost） | 地址写错 | 用 IP 或可解析主机名，去掉多余空格 |
| 认证被拒绝（Auth cancel / denied） | 用户名错、密码首尾空格、私钥被截断 | `whoami` 核对用户；重贴私钥完整 PEM；注意密码空格 |
| 私钥解析失败 | PEM 不完整、换行被吞、口令错 | 确认含 BEGIN/END；整段复制；口令留空或填对 |
| 指纹不匹配 | 重装过 Termux，或中间人风险 | 先停手排查；确认重装过才在设置点「信任新指纹」 |
| 执行超时 | 命令挂住（`top`、交互 `vim`、长构建） | 换非交互命令；加 `-y`；调大 `timeoutSec`；长任务分步跑 |
| 连上又断 | 后台被清理、WiFi 切流量、心跳失效 | 给 Termux 电池白名单；保持网络；客户端会自动重连一次 |
| 连接被中途中止（Software caused connection abort / ECONNABORTED） | Termux 被后台清理、网络切换、sshd 重启，或握手/认证途中被对端断开 | 先重连；反复出现给 Termux 电池白名单、保活网络，必要时 Termux 内重启 `sshd`；核对用户名/密码/私钥 |
| 连接被重置（Connection reset / broken pipe / reset by peer） | 网络抖动、NAT 老化或 sshd 断开 | 客户端自动重建会话；持续失败重启 Termux sshd，检查网络是否稳定 |
| 会话失效（channel not opened / session down / lost connection） | 复用了半开连接 | 客户端已丢弃坏会话重建；若仍报错，重启 Termux sshd 后再测 |

排障顺序：

1. `termux_status` / 设置页「测试 Termux」：先看是连不上、认证失败还是指纹不符。
2. 连不上：sshd 起了吗？端口对吗？本机回环还是局域网 IP？
3. 认证失败：用户对不对？私钥换行截断没？密码有没有空格？
4. 指纹不符：确实重装过 Termux 才信任新指纹，否则先排查。
5. 执行超时：命令是否交互式挂起；拆小步骤、加超时。

## 8. 在 Termux 里克隆 / 构建

- 克隆外部仓库：遵循 `git-clone.md`；大仓库 `--depth 1`，目标落在 Termux 家目录或工作区映射目录。
- 在 Termux 内编译：见 `cli-build-termux.md`；手机端工具链有限，首次构建建议放 PC/CI，Termux 只做增量。
- 所有命令必须在 §6 红线之外；凭证不进项目文件。

## 9. 与技能闸门的关系

`termux_exec` 属于写类工具：**没读完技能就调它，同样会被拒绝**。先 `skills_index` → `skill_read(termux.md)` → 再执行。
