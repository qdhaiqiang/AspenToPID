(ns aspen-to-pid.repository
  "通过 HugSQL 访问资源与不可变版本。"
  (:require [hugsql.adapter.next-jdbc :as adapter]
            [hugsql.core :as hugsql]))

(hugsql/def-db-fns "sql/assets.sql" {:adapter (adapter/hugsql-adapter-next-jdbc)})
