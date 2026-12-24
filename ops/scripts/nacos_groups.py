"""个人 Nacos 只用两个分组：DEFAULT_GROUP 放全部常规配置；FLEET_SECURITY 是唯一的跨分组特例，放服务间调用的安全策略，
服务账号只读，受它约束的服务改不了它（设计第一期第 3 节）。其余分组一律拒绝。"""
from pathlib import Path

DEFAULT_GROUP = "DEFAULT_GROUP"
FLEET_SECURITY = "FLEET_SECURITY"
GROUPS = (DEFAULT_GROUP, FLEET_SECURITY)
# 含凭据的渲染结果放 Git 外的私有目录，按环境名、分组分子目录（<环境名>/<分组>）。
RENDERED = Path.home() / ".config/kellen-github/nacos-rendered"
