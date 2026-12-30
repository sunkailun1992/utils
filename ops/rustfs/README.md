# RustFS：github-dev 的 S3 兼容存储

2026-12-15 起 NAS 上的 `orb-rustfs`（RustFS 1.0.7）接替 MinIO。存储控制台里的“S3 兼容存储”指向它；默认平台仍是阿里云 OSS，它只在明确选用时才写入。

这一页只讲 NAS 现网。新的服务器用[中间件编排](../compose/middleware/README.md)的分组 `storage`，证书、桶与账号都由它备好。

## 服务

| 项 | 值 |
|---|---|
| 镜像 | `rustfs/rustfs:1.0.7`，编排里按摘要固定，`pull_policy: never` |
| 端口 | 只发布 S3 端口：宿主机 18900 → 容器 9000，仅 HTTPS。网页控制台关着（`RUSTFS_CONSOLE_ENABLE=false`） |
| 数据 | 编排目录的 `rustfs_data/`，属主 10001 |
| 证书 | 编排目录的 `rustfs_tls/`（`rustfs_cert.pem`、`rustfs_key.pem`，只有属主 10001 能读），mkcert 签发，2029-03-15 到期 |
| 日志 | 容器标准输出（`RUSTFS_OBS_LOG_DIRECTORY` 置空；镜像默认写 `/logs` 文件） |
| 健康检查 | `https://127.0.0.1:9000/health`；从外面看就绪用 `/health/ready` |
| 根密钥 | 只在编排里，只给初始化脚本用，应用不用它 |

## 初始化

`init-github-dev.sh` 建桶 `github-dev-files`、策略 `github-dev-files-rw`（内容见 `app-policy.json`，只限这一个桶的读、写、删、列）和应用用户 `github-dev-ai`，再用应用凭据自查：自己的桶能读写删列，匿名读、建桶、读别的桶、管理接口都被拒。在维护者的 Mac 上执行，可以重复：

```bash
NAS_SSH=<NAS 的 ssh 主机别名> ./run-init.sh > /dev/null
```

用户已经存在时不动它的密钥，也没有输出。

## 换应用密钥

```bash
umask 077
NAS_SSH=<NAS 的 ssh 主机别名> ./run-init.sh rotate > <0600 的私有文件>
```

旧密钥立即失效。马上在 admin-web 的“文件存储”里编辑这条配置，“凭据操作”选“替换凭据，成对输入新值”，保存后跑一次“读写探测”，再删掉私有文件。中途失败、没有拿到输出时，重跑一次 `rotate` 即可。

## 换证书

```bash
mkcert -ecdsa -cert-file rustfs_cert.pem -key-file rustfs_key.pem <与 Keycloak 相同的主机名> rustfs.github-dev.internal orb-rustfs
```

放进 `rustfs_tls/`（属主 10001，文件 0400），重启 `orb-rustfs`，再删掉本机副本。

## 接进存储控制台

1. 把 RustFS 的来源（`https://主机:18900`，不带路径）加进 ai 私有环境的 `AI_STORAGE_ALLOWED_ORIGINS`（逗号分隔），重启 ai。不在这份名单里的地址，控制台会拒绝保存。
2. 在 admin-web 的“文件存储”里点“新增存储”，供应商类型选 S3 兼容存储：存储桶 `github-dev-files`，区域留空。保存后跑一次“读写探测”。“允许新上传”开着（维护者 2026-12-15 定）：新上传只进默认平台，默认仍是阿里云 OSS，所以现在没有文件写到这里。接口地址保存以后在后台改不了，要换见[装好以后要调整什么](../compose/middleware/README.adjust.md)的“换 IP、端口或域名”。

设为默认平台之前，要先做浏览器用预签名 PUT 上传：现有的表单签名只支持 OSS 与 COS，对 S3 兼容存储会报不支持，直接设成默认，浏览器上传会失败。

## 回滚

先在控制台停用新上传或删除这条配置。历史文件按记录里的平台读取，有文件存在 RustFS 上时不能撤服务。再从编排里去掉 `orb-rustfs` 一段并删除容器；编排的备份后缀是 `.before-rustfs-20261215`。`rustfs_data/` 与 `rustfs_tls/` 留到确认不再需要为止。
