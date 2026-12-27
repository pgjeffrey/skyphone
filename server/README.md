# 远程任务后台

你的程序通过 HTTP 接口发送一句文字任务，手机自动执行，做完再发下一条。

```
你的程序 ──HTTP──▶ 本后台 ◀──手机主动连接（WSS）── 手机
                      │                              │
                      └─ 代为建立连接（保管 key）      └─ 屏幕视频（WebRTC）──▶ 千问实时模型
```

- 手机主动连接后台，手机不需要公网地址，断线会自动重连。
- 屏幕视频从手机直接发给阿里云，不经过后台。没有任务时不发送画面。
- 千问的 key 只保存在后台，不会下发到手机。

## 1. 启动后台

需要一台手机能访问到的服务器。在云安全组放行 TCP 8443。

### 一键安装（Ubuntu 22.04 以上、Debian 12 以上）

把 `203.0.113.7` 换成服务器的公网 IP：

```bash
git clone --depth 1 -b feat/remote-tasks https://github.com/pgjeffrey/skyphone
sudo bash skyphone/server/install.sh 203.0.113.7
```

按提示输入千问的 key 和业务空间 ID，完成后显示配对码。后台会开机自启。再次执行同一条命令就是升级，配对码不变。

```bash
sudo skyphone-task --status            # 手机是否在线
sudo skyphone-task "打开系统设置"       # 发送任务并等待结果
sudo journalctl -u skyphone -f         # 查看日志
```

令牌和证书在 `/var/lib/skyphone/`，千问凭据在 `/etc/skyphone.env`。

### 手动启动

需要 Python 3.10 以上和 `openssl`。

```bash
cd server
python3 -m venv venv && venv/bin/pip install -r requirements.txt
```

把阿里云百炼的凭据写入 `~/.dashscope.env`，再执行 `chmod 600 ~/.dashscope.env`：

```
DASHSCOPE_API_KEY=你的 key
DASHSCOPE_WORKSPACE_ID=你的业务空间 ID
```

把 `203.0.113.7` 换成服务器的公网 IP 或域名：

```bash
venv/bin/python skyphone_server.py --public-host 203.0.113.7 --pair   # 显示配对码
venv/bin/python skyphone_server.py --public-host 203.0.113.7          # 启动
```

配对码等同于密码，只发给要控制的那部手机。它包含服务器证书的指纹，手机只信任这一台服务器，所以不需要购买域名和证书。
如果前面已有配置好证书的反向代理，加上 `--behind-proxy`，后台只监听 `127.0.0.1`，不再自己加密。

令牌和证书保存在 `~/.skyphone-server/`。删除这个目录后重新启动，旧配对码和旧令牌全部失效。

## 2. 手机设置

1. 安装 APK，打开 Skyphone，选择“不用 ChatGPT，使用远程任务”，粘贴配对码。
2. 点“启动”，按提示允许麦克风、开启无障碍服务，并允许共享**整个屏幕**。
3. 页面显示“已连接，等待任务”即可。请保持充电，不要锁屏。

无障碍开关是灰色时：系统设置 → 应用 → Skyphone → 右上角菜单 → 允许受限制的设置。

## 3. 发送任务

下面是手动启动时的路径。一键安装时把 `~/.skyphone-server` 换成 `/var/lib/skyphone`，并用 root 执行。

```bash
API=$(python3 -c "import json,os;print(json.load(open(os.path.expanduser('~/.skyphone-server/tokens.json')))['api'])")
URL=https://127.0.0.1:8443
CA=~/.skyphone-server/cert.pem

curl --cacert $CA -H "Authorization: Bearer $API" $URL/v1/status
curl --cacert $CA -H "Authorization: Bearer $API" $URL/v1/tasks -d '{"text":"打开系统设置，把蓝牙打开"}'
curl --cacert $CA -H "Authorization: Bearer $API" "$URL/v1/tasks/任务ID?wait=60"
curl --cacert $CA -H "Authorization: Bearer $API" -X POST $URL/v1/tasks/任务ID/cancel
```

| 接口 | 说明 |
| --- | --- |
| `GET /v1/status` | 手机是否在线、正在执行哪个任务 |
| `POST /v1/tasks` | 发送任务。`text` 必填；`max_steps` 默认 40；`timeout` 默认 300 秒 |
| `GET /v1/tasks/{id}?wait=60` | 查询结果。`wait` 表示最多等多少秒（上限 120），做完立即返回 |
| `POST /v1/tasks/{id}/cancel` | 取消任务 |

`status` 为 `running`、`succeeded`、`failed` 或 `cancelled`。`answer` 是模型对结果的说明，`steps` 是每一步操作。

一次只能执行一个任务。正在执行时再发会返回 409 `busy`，手机不在线返回 503 `phone_offline`。

```python
import json, ssl, urllib.request
from pathlib import Path

home = Path.home() / ".skyphone-server"
api = json.loads((home / "tokens.json").read_text())["api"]
tls = ssl.create_default_context(cafile=str(home / "cert.pem"))

def call(path, body=None):
    request = urllib.request.Request("https://127.0.0.1:8443" + path, headers={"Authorization": f"Bearer {api}"},
                                     data=json.dumps(body).encode() if body else None)
    return json.load(urllib.request.urlopen(request, context=tls, timeout=130))

for text in ["打开系统设置，把蓝牙打开", "回到桌面，打开计算器"]:
    task = call("/v1/tasks", {"text": text})
    while task["status"] == "running":
        task = call(f"/v1/tasks/{task['id']}?wait=60")
    print(task["status"], task["answer"], task["error"])
    if task["status"] != "succeeded":
        break
```

常见的 `error`：

| 值 | 含义 |
| --- | --- |
| `not_possible` | 模型认为做不到，或需要人处理，原因在 `answer` 里 |
| `phone_locked` | 手机锁屏或熄屏 |
| `accessibility_off` | 无障碍服务被关闭 |
| `screen_sharing_ended` | 系统结束了屏幕共享，需要在手机上重新启动 |
| `interrupted` | 手机应用重启过。任务可能已做了一半，不会自动重发 |
| `timeout`、`too_many_steps` | 超过时间或步数上限 |
| `model_unavailable` | 连不上千问 |

## 4. 已知限制

- 手机重启、锁屏或应用被系统关闭后，必须有人在手机上重新允许共享屏幕。这是安卓的安全规定。
- 没有明确写在任务里的付款、下单、删除和发消息等操作，模型会按提示词拒绝。提示词不是绝对保证，不要用在有支付权限的手机上。
- 遇到验证码、密码和指纹会停下并返回 `not_possible`。银行等禁止截屏的页面是黑屏，无法操作。
- 模型会出错。重要结果请用别的办法核实，不要只看 `succeeded`。
- 千问要求连接时先有声音，手机每次连接会打开麦克风约 1 秒，发送的是静音。
- 关闭语音检测的用法在千问 WebRTC 文档里没有说明，阿里云以后可能改变。
- 任务记录只在内存里，后台重启后清空。

## 测试

```bash
venv/bin/python -m unittest discover -s .
```
