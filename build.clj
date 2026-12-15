(ns build
  "基础版 uberjar 打包：先运行 prepare-build 与 shadow-cljs release，再执行 clojure -T:build uber。"
  (:require [clojure.tools.build.api :as b]))

(def class-dir "target/classes")
(def uber-file "target/aspen-to-pid.jar")
(def basis (delay (b/create-basis {:project "deps.edn"})))

(defn uber
  "把后端源码、resources（含已编译前端）和依赖打成单一 jar。"
  [_]
  (when-not (.exists (java.io.File. "resources/public/js/main.js"))
    (throw (ex-info "前端未编译；请先运行 node scripts/prepare-build.mjs 和 npx shadow-cljs release app" {})))
  (b/delete {:path "target"})
  (b/copy-dir {:src-dirs ["src/clj" "src/cljc" "resources"] :target-dir class-dir})
  ;; Exclude development modules left behind by shadow-cljs watch.
  (b/delete {:path (str class-dir "/public/js/cljs-runtime")})
  (b/compile-clj {:basis @basis :src-dirs ["src/clj" "src/cljc"] :class-dir class-dir})
  (b/uber {:class-dir class-dir
           :uber-file uber-file
           :basis @basis
           :manifest {"Main-Class" "aspen_to_pid.core"}})
  (println "已生成" uber-file "；在仓库根目录用 java -jar 运行（CAD/布局检查仍依赖本机 Python/Node/.NET）"))
