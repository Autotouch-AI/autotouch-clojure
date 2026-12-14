(ns build
  (:require [clojure.tools.build.api :as b]
            [deps-deploy.deps-deploy :as dd]))

(def lib 'io.github.autotouch-ai/autotouch)
(def version "0.1.0")
(def class-dir "target/classes")
(def basis (delay (b/create-basis {:project "deps.edn"})))
(def jar-file (format "target/%s-%s.jar" (name lib) version))

(def pom-data
  [[:description "Official Clojure SDK for the Autotouch AI REST API"]
   [:url "https://github.com/Autotouch-AI/autotouch-clojure"]
   [:licenses
    [:license
     [:name "MIT License"]
     [:url "https://opensource.org/licenses/MIT"]]]
   [:developers
    [:developer
     [:name "Autotouch AI"]
     [:url "https://www.autotouch.ai"]]]
   [:scm
    [:url "https://github.com/Autotouch-AI/autotouch-clojure"]
    [:connection "scm:git:https://github.com/Autotouch-AI/autotouch-clojure.git"]
    [:developerConnection "scm:git:ssh://git@github.com/Autotouch-AI/autotouch-clojure.git"]
    [:tag (str "v" version)]]])

(defn clean
  "Remove build artifacts under target/."
  [_]
  (b/delete {:path "target"}))

(defn jar
  "Build the library JAR and Maven POM under target/."
  [_]
  (clean nil)
  (b/write-pom {:class-dir class-dir
                :lib lib
                :version version
                :basis @basis
                :src-dirs ["src"]
                :pom-data pom-data})
  (b/copy-dir {:src-dirs ["src"]
               :target-dir class-dir})
  (b/jar {:class-dir class-dir
          :jar-file jar-file})
  (println "Built" jar-file))

(defn deploy
  "Build and deploy the library JAR to Clojars using CLOJARS_USERNAME and CLOJARS_PASSWORD."
  [_]
  (jar nil)
  (dd/deploy {:installer :remote
              :artifact (b/resolve-path jar-file)
              :pom-file (b/pom-path {:lib lib :class-dir class-dir})}))
