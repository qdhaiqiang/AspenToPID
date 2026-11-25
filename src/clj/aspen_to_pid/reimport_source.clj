(ns aspen-to-pid.reimport-source
  "严格解析用于重导入的原始约定 JSON；不信任浏览器传入的解析结果或摘要。"
  (:require [aspen-to-pid.contract :as contract]
            [clojure.data.json :as json] [clojure.string :as str]))

(defn- invalid! [message] (throw (ex-info message {:error/code :invalid})))

(defn strip-leading-bom
  "仅移除文本开头的 UTF-8 BOM；来源摘要仍应使用原始字节。"
  [^String text]
  (if (and (pos? (.length text)) (= \uFEFF (.charAt text 0))) (.substring text 1) text))

(defn- well-formed-unicode? [^String text]
  (loop [i 0]
    (if (>= i (.length text)) true
        (let [ch (.charAt text i)]
          (cond
            (Character/isHighSurrogate ch)
            (and (< (inc i) (.length text)) (Character/isLowSurrogate (.charAt text (inc i)))
                 (recur (+ i 2)))
            (Character/isLowSurrogate ch) false
            :else (recur (inc i)))))))

(defn- safe-json-number? [^String raw]
  (let [value (Double/parseDouble raw)
        nonzero (boolean (re-find #"[1-9]" (first (str/split raw #"[eE]" 2))))]
    (and (Double/isFinite value)
         (not (and (zero? value) nonzero))
         (not (and (== value (Math/rint value)) (> (Math/abs value) 9007199254740991.0))))))

(defn validate-json-text!
  "检查完整 JSON 的重复字段、顶层值和字符串 Unicode；失败时抛异常。"
  [^String decoded]
  (let [factory (doto (com.fasterxml.jackson.core.JsonFactory.)
                  (.enable com.fasterxml.jackson.core.JsonParser$Feature/STRICT_DUPLICATE_DETECTION))]
    (with-open [parser (.createParser factory decoded)]
      (loop [depth 0 roots 0]
        (if-let [token (.nextToken parser)]
          (let [start? (contains? #{com.fasterxml.jackson.core.JsonToken/START_OBJECT
                                    com.fasterxml.jackson.core.JsonToken/START_ARRAY} token)
                end? (contains? #{com.fasterxml.jackson.core.JsonToken/END_OBJECT
                                  com.fasterxml.jackson.core.JsonToken/END_ARRAY} token)
                roots (if (and (zero? depth) (not end?)) (inc roots) roots)]
            (when (> roots 1) (throw (ex-info "存在多个 JSON 值" {})))
            (when (and (contains? #{com.fasterxml.jackson.core.JsonToken/FIELD_NAME
                                   com.fasterxml.jackson.core.JsonToken/VALUE_STRING} token)
                       (not (well-formed-unicode? (.getText parser))))
              (throw (ex-info "JSON 含未配对的 Unicode 代理项" {})))
            (when (and (contains? #{com.fasterxml.jackson.core.JsonToken/VALUE_NUMBER_INT
                                   com.fasterxml.jackson.core.JsonToken/VALUE_NUMBER_FLOAT} token)
                       (not (safe-json-number? (.getText parser))))
              (throw (ex-info "JSON 数字超出安全表示范围" {})))
            (recur (cond start? (inc depth) end? (dec depth) :else depth) roots))
          (when (zero? roots) (throw (ex-info "空 JSON" {}))))))))

(defn parse-json-source
  "严格解析源文件并返回独立字节副本、摘要与 JSON；不推断模型来源。"
  [source]
  (when-not (= (class source) (class (byte-array 0))) (invalid! "结果文件字节无效"))
  (let [bytes (aclone ^bytes source)]
    (when (> (alength bytes) (* 2 1024 1024))
      (throw (ex-info "结果文件超过 2 MB" {:error/code :too-large})))
    (let [decoder (doto (.newDecoder java.nio.charset.StandardCharsets/UTF_8)
                    (.onMalformedInput java.nio.charset.CodingErrorAction/REPORT)
                    (.onUnmappableCharacter java.nio.charset.CodingErrorAction/REPORT))
          decoded-raw (try (str (.decode decoder (java.nio.ByteBuffer/wrap bytes)))
                           (catch java.nio.charset.CharacterCodingException _ (invalid! "结果文件必须是有效 UTF-8 编码")))
          decoded (strip-leading-bom decoded-raw)]
      (try
        (validate-json-text! decoded)
        (catch Exception _ (invalid! "结果文件不是有效 JSON，或含重复字段、无效 Unicode、超范围数字或多余数据")))
      (let [model (try (json/read-str decoded) (catch Exception _ (invalid! "结果文件不是有效 JSON")))]
        (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256") bytes)
              sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte))) digest))]
          {:bytes bytes :size (alength bytes) :sha256 sha :model model})))))

(defn parse-source
  "严格解析约定结果 JSON 并验证工艺模型。"
  [source]
  (let [result (parse-json-source source)]
    (when-not (contract/valid-case? (:model result))
      (invalid! "结果文件不符合约定 JSON 数据契约；此预览暂不支持其他格式"))
    result))
