-- Keycloak 与 OpenBao 各一个同名角色、一个同名库；库只对自己的角色开放。三句都只在缺的时候才执行。
SELECT format('CREATE ROLE %I LOGIN', item)
  FROM unnest(ARRAY['keycloak', 'openbao']) AS wanted(item)
 WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = item)
\gexec

SELECT format('CREATE DATABASE %I OWNER %I', item, item)
  FROM unnest(ARRAY['keycloak', 'openbao']) AS wanted(item)
 WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = item)
\gexec

-- 新库缺省允许任何角色连接；acldefault 用来看出“还没改过”的库。
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', datname)
  FROM pg_database
 WHERE datname IN ('keycloak', 'openbao')
   AND EXISTS (SELECT FROM aclexplode(coalesce(datacl, acldefault('d', datdba))) WHERE grantee = 0)
\gexec
