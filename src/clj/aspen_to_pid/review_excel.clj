(ns aspen-to-pid.review-excel
  "五表往返。表头由保存版本生成，复合值使用 JSON，位号和标识按原文处理。"
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [aspen-to-pid.reimport-source :as strict])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.util.zip ZipInputStream]
           [org.apache.poi.xssf.usermodel XSSFWorkbook]
           [org.apache.poi.ss.usermodel CellType FillPatternType IndexedColors]
           [org.apache.poi.ss.util CellRangeAddress]))

(def sections [["equipment" "设备表"] ["lines" "管线表"] ["instruments" "仪表阀门表"]
               ["signals" "信号表"] ["causes" "联锁因果表"]])
(def labels {"tag" "位号" "name" "名称" "from" "起点" "to" "终点" "pipe_class" "管道等级"
             "pressure_pa_abs" "绝压 Pa" "temperature_k" "温度 K" "mass_flow_kg_h" "质量流量 kg/h"
             "equipment_id" "设备 ID" "source_id" "源 ID" "target_id" "目标 ID" "effects" "动作"
             "type" "类型" "function" "功能" "stream_id" "物流 ID" "cause" "原因"})
(defn- ensure! [ok message]
  (when-not ok (throw (ex-info message {:error/code :invalid}))))
(defn- columns [rows]
  (->> rows (mapcat #(keys (get % "fields"))) distinct
       (sort-by (fn [k] [(case k "tag" 0 "name" 1 2) k])) vec))
(defn- headings [ks]
  (into ["图页 ID" "对象 ID"] (map #(if-let [label (labels %)] (str label " / " %) %) ks)))
(defn- text-value [v]
  (cond (nil? v) "" (string? v) (if (empty? v) "\"\"" v) :else (json/write-str v :escape-unicode false)))

(defn- write-row! [sh n values style]
  (let [row (.createRow sh (int n))]
    (doseq [[i v] (map-indexed vector values)]
      (let [cell (.createCell row (int i))
            value (text-value v)]
        (ensure! (<= (count value) 32767) "单元格过长，请使用 JSON 模板。")
        (.setCellValue cell ^String value)
        (.setCellStyle cell style)))))

(defn export-book [register]
  (with-open [book (XSSFWorkbook.) out (ByteArrayOutputStream.)]
    (let [header (.createCellStyle book)
          normal (.createCellStyle book)
          font (doto (.createFont book) (.setBold true) (.setColor (.getIndex IndexedColors/WHITE)))
          meta (.createSheet book "版本与说明")
          groups (group-by #(get % "table") (get register "rows"))]
      (.setFont header font)
      (.setFillForegroundColor header (.getIndex IndexedColors/DARK_TEAL))
      (.setFillPattern header FillPatternType/SOLID_FOREGROUND)
      (.setDataFormat normal (.getFormat (.createDataFormat book) "@"))
      (.setColumnWidth meta 0 6000)
      (.setColumnWidth meta 1 26000)
      (doseq [[i pair] (map-indexed vector
                          [["校审清单" "连续精馏 · 仅供核对，未经工程签发"]
                           ["版本绑定" (dissoc register "rows")]
                           ["填写" "保留页签、列名、图页与对象 ID。可调整行序。空白表示无值，嵌套对象与数组按 JSON 填写。"]
                           ["比对" "请用独立资料复核，禁止公式、宏和外部链接。上传不会改动图纸。"]])]
        (write-row! meta i pair (if (zero? i) header normal)))
      (doseq [[table title] sections]
        (let [sh (.createSheet book title) rows (groups table) ks (columns rows)]
          (write-row! sh 0 (headings ks) header)
          (doseq [i (range (+ 2 (count ks)))] (.setColumnWidth sh i (if (< i 2) 10500 7600)))
          (doseq [[i row] (map-indexed vector rows)]
            (write-row! sh (inc i) (into [(get row "sheet") (get row "id")] (map (get row "fields") ks)) normal))
          (.createFreezePane sh 2 1)
          (.setAutoFilter sh (CellRangeAddress. 0 (count rows) 0 (inc (count ks))))))
      (.write book out)
      (.toByteArray out))))

(defn- inspect-zip! [bytes]
  (ensure! (<= 1 (alength ^bytes bytes) 4100000) "仅接受 4 MB 以内的 Excel 校审清单。")
  (with-open [zip (ZipInputStream. (ByteArrayInputStream. bytes))]
    (loop [left 24000000 names #{}]
      (when-let [part (.getNextEntry zip)]
        (let [n (str/lower-case (.getName part))]
          (ensure! (and (< (count names) 160) (not (names n))
                        (not (re-find #"vba|externallinks|embeddings|\.bin$|connections\.xml|\.\." n)))
                   "请移除宏、嵌入对象及外部链接。")
          (let [raw (.readNBytes zip (inc left)) size (alength raw)]
            (ensure! (<= size left) "工作簿解压后超限，请分册。")
            (when (str/ends-with? n ".rels")
              (ensure! (not (re-find #"(?i)TargetMode\s*=\s*['\"]External" (String. raw "UTF-8"))) "请移除外部链接。"))
            (recur (- left size) (conj names n))))))))

(defn- value [cell]
  (when cell
    (case (str (.getCellType cell))
      "BLANK" nil
      "STRING" (.getStringCellValue cell)
      "NUMERIC" (.getNumericCellValue cell)
      "BOOLEAN" (.getBooleanCellValue cell)
      (throw (ex-info "工作簿含公式或错误单元格，请改为明确值。" {:error/code :invalid})))))

(defn- decode [old v]
  (cond
    (or (nil? v) (= v "")) (when (some? old) nil)
    (= v (text-value old)) old
    (and (string? v) (or (number? old) (map? old) (vector? old) (boolean? old)))
    (do (strict/validate-json-text! v) (json/read-str v))
    :else v))

(defn import-book [expected bytes]
  (try
    (inspect-zip! bytes)
    (with-open [book (XSSFWorkbook. (ByteArrayInputStream. bytes))]
      (let [meta (.getSheet book "版本与说明") groups (group-by #(get % "table") (get expected "rows"))]
        (ensure! (and meta (= 6 (.getNumberOfSheets book)) (not (.isMacroEnabled book))
                      (every? #(.getSheet book (second %)) sections)) "请保留版本页和全部五张工程清单。")
        (doseq [sheet book]
          (ensure! (< (.getLastRowNum sheet) 30001) "清单行数超限。")
          (doseq [row sheet cell row] (value cell)))
        (ensure! (= (text-value (dissoc expected "rows")) (value (.getCell (.getRow meta 1) 1)))
                 "Excel 与当前图纸、版本或快照不匹配。")
        (assoc expected "rows"
               (vec
                (mapcat
                 (fn [[table title]]
                   (let [sh (.getSheet book title) rows (groups table) ks (columns rows)
                         original (into {} (for [r rows] [[(get r "sheet") (get r "id")] (get r "fields")]))
                         head (.getRow sh 0) width (+ 2 (count ks))]
                     (ensure! (and head (= width (.getLastCellNum head))
                                   (= (headings ks) (mapv #(value (.getCell head (int %))) (range width))))
                              (str title " 表头不匹配，请用当前模板。"))
                     (for [row sh :when (pos? (.getRowNum row))
                           :let [cells (mapv #(value (.getCell row (int %))) (range width))
                                 [sheet id] cells prev (original [sheet id])
                                 _ (ensure! (<= (.getLastCellNum row) width) (str title " 出现模板外的列。"))]
                           :when (some #(and (some? %) (not= "" %)) cells)]
                       {"sheet" sheet "id" id "table" table
                        "fields" (into {} (for [[k v] (map vector ks (drop 2 cells))
                                               :when (or (contains? prev k) (and (some? v) (not= v "")))]
                                           [k (decode (get prev k) v)]))}))) sections)))))
    (catch clojure.lang.ExceptionInfo e (throw e))
    (catch Exception _ (throw (ex-info "Excel 无法解析，请检查文件、单元格类型与 JSON 字段。" {:error/code :invalid})))))
