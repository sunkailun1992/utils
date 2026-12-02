locals {
  trust_domain = "github-dev"
  # 第一期接入服务身份的 8 个 Dubbo 服务（设计第一期第 1 节）；角色、证书认证、AppRole 与签发策略按服务各一份
  services = ["user", "ai", "ai-agent", "ai-memory", "mcp", "message", "rag", "report"]
}
