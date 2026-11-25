(ns aspen-to-pid.limits
  "普通 JSON 保存请求与版本快照共享的大小约束。")

(def max-json-request-bytes (* 4 1024 1024))
(def max-serialized-snapshot-bytes (- max-json-request-bytes 8192))

(defn snapshot-fits? [serialized]
  (<= (alength (.getBytes ^String serialized java.nio.charset.StandardCharsets/UTF_8))
      max-serialized-snapshot-bytes))

(defn preview-snapshot-fits? [serialized]
  (<= (alength (.getBytes ^String serialized java.nio.charset.StandardCharsets/UTF_8))
      (- max-serialized-snapshot-bytes 8192)))
