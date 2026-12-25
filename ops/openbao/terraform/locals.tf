locals {
  trust_domain = var.trust_domain
  # 第一期接入服务身份的 8 个 Dubbo 服务（设计第一期第 1 节）与第二期的网关（出站 mTLS、管理端口 HTTPS）；
  # 角色、证书认证、AppRole 与签发策略按服务各一份
  services = ["user", "ai", "ai-agent", "ai-memory", "mcp", "message", "rag", "report", "gateway"]
  # 第二期：由 NAS 上的 OpenBao Agent 续签的非 Java 工作负载。Agent 的 pkiCert 模板让 OpenBao 生成私钥交给 Agent 写盘（OpenBao 不保存），
  # 只给各自的 Agent 一个 AppRole；证书用途按角色收窄
  agent_workloads = {
    # 检索引擎的 Envoy 边车：只当服务器
    "rag-engine" = { server = true, client = false }
    # 抓取各服务的 Prometheus：只当客户端
    "prometheus" = { server = false, client = true }
  }
  # 第二期：本机开发工具（curl、全链路验证脚本）的客户端身份，只在 dev 的白名单里；本机生成私钥、用 AppRole 签 CSR
  tools = ["dev-tools"]
  # 第三期：user 签事务令牌用的 Transit 钥（transit.tf 建钥，policies.tf 的 user-tts 策略只许用它签名与读公钥）
  txn_signing_key = "fleet-txn-token"
}
