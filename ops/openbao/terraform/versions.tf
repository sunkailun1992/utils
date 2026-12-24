# OpenBao 配置（个人 GitHub 服务身份第一期，设计第一期第 2 节）：用 hashicorp/vault Provider 管 NAS 上 OpenBao 的 PKI 角色、
# 认证方法、策略与维护者登录（第 1 步在 NAS 临时环境核对过 5.14 能管 OpenBao 2.7.3）。审计设备写在服务端配置里（声明式），不在这里。
# 状态文件含 AppRole 的 role_id，放仓库外的私有目录，init 时用 -backend-config 指定路径，不把本机路径写进仓库。
terraform {
  required_version = ">= 1.14.0"
  required_providers {
    vault = {
      source  = "hashicorp/vault"
      version = "~> 5.14"
    }
  }
  backend "local" {}
}
