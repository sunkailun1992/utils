-- FLEET_DATABASES 里的每个名字各一个角色、一个同名库，库只对自己的角色开放。三句都只在缺的时候才执行。
\getenv names FLEET_DATABASES

SELECT format('CREATE ROLE %I LOGIN', item)
  FROM unnest(string_to_array(:'names', ' ')) AS wanted(item)
 WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = item)
\gexec

SELECT format('CREATE DATABASE %I OWNER %I', item, item)
  FROM unnest(string_to_array(:'names', ' ')) AS wanted(item)
 WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = item)
\gexec

-- 新库缺省允许任何角色连接；acldefault 用来看出“还没改过”的库。
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', datname)
  FROM pg_database
 WHERE datname = ANY (string_to_array(:'names', ' '))
   AND EXISTS (SELECT FROM aclexplode(coalesce(datacl, acldefault('d', datdba))) WHERE grantee = 0)
\gexec
