(ns eacl.operator.mixed-subject-type-test
  "Lookups and counts agree with the point check when an exclusion or
  intersection operand relation does not declare the requested subject type,
  and when two operands name the same relation."
  (:require [#?(:clj clojure.test :cljs cljs.test) :refer [deftest is testing]]
            [datascript.core :as ds]
            [eacl.core :as eacl]
            [eacl.datascript.core :as datascript]))

(def schema
  "definition user {}
   definition service {}
   definition folder {
     relation viewer: user | service
     relation banned: user
     permission allowed = viewer - banned
   }
   definition document {
     relation viewer: user | service
     relation banned: user
     relation editor: user | service
     relation auditor: service
     relation parent: folder
     permission allowed = viewer - banned
     permission both = viewer & banned
     permission banned_only = banned - viewer
     permission audited = auditor & viewer
     permission nested = (viewer - banned) & editor
     permission nested_union = (viewer - banned) + auditor
     permission inherited = parent->allowed
     permission inherited_and_edited = parent->allowed & editor
     permission self_excluded = viewer - viewer
     permission self_intersected = viewer & viewer
     permission repeated_operand = viewer & viewer & editor
     permission chained_exclusion = viewer - banned - auditor
     permission excluded_exclusion = viewer - (banned - viewer)
     permission folded_self_exclusion = viewer - (viewer + viewer)
     permission referenced_self_exclusion = self_excluded + editor
   }")

(def permissions
  [:allowed :both :banned_only :audited :nested :nested_union :inherited
   :inherited_and_edited :self_excluded :self_intersected :repeated_operand
   :chained_exclusion :excluded_exclusion :folded_self_exclusion
   :referenced_self_exclusion])

(def subjects
  {:user (mapv #(eacl/spice-object :user (str "user-" %)) (range 3))
   :service (mapv #(eacl/spice-object :service (str "service-" %)) (range 3))})

(def documents
  (mapv #(eacl/spice-object :document (str "document-" %)) (range 4)))

(def folders
  (mapv #(eacl/spice-object :folder (str "folder-" %)) (range 2)))

(defn- relationships []
  (let [[u0 u1 u2] (:user subjects)
        [s0 s1 s2] (:service subjects)
        [d0 d1 d2 d3] documents
        [f0 f1] folders]
    (mapv
     (fn [[subject relation resource]]
       (eacl/->Relationship subject relation resource))
     [[u0 :viewer d0] [u1 :viewer d0] [s0 :viewer d0] [s1 :viewer d0]
      [u1 :banned d0] [u2 :banned d0]
      [s0 :viewer d1] [u0 :viewer d1] [u0 :banned d1]
      [s2 :viewer d2] [s0 :editor d0] [s2 :editor d2] [u0 :editor d0]
      [s1 :auditor d0] [s2 :auditor d1] [s0 :auditor d2]
      [u2 :banned d3]
      [f0 :parent d1] [f0 :parent d3] [f1 :parent d2]
      [u0 :viewer f0] [s1 :viewer f0] [u1 :viewer f0] [u1 :banned f0]
      [s0 :viewer f1] [u2 :banned f1]
      [s1 :editor d1] [s0 :editor d2]])))

(defn- client []
  (let [conn (datascript/create-conn)
        client (datascript/make-client conn {})]
    (eacl/write-schema! client schema)
    (ds/transact! conn
                  (mapv (fn [{:keys [id]}] {:eacl/id id})
                        (concat (mapcat val subjects) documents folders)))
    (eacl/create-relationships! client (relationships))
    client))

(defn- ids [page] (set (map :id (:data page))))

(deftest lookups-and-counts-agree-with-check-across-subject-types-test
  (let [client (client)]
    (doseq [permission permissions
            [subject-type typed-subjects] subjects]
      (testing (str permission " " subject-type)
        (doseq [subject typed-subjects]
          (let [expected (set (keep #(when (eacl/can? client subject permission %)
                                       (:id %))
                                    documents))
                query {:subject subject :permission permission
                       :resource/type :document}]
            (is (= expected (ids (eacl/lookup-resources
                                  client (assoc query :first 100))))
                [:lookup-resources (:id subject)])
            (is (= (count expected)
                   (:count (eacl/count-resources client query)))
                [:count-resources (:id subject)])))
        (doseq [document documents]
          (let [expected (set (keep #(when (eacl/can? client % permission document)
                                       (:id %))
                                    typed-subjects))
                query {:resource document :permission permission
                       :subject/type subject-type}]
            (is (= expected (ids (eacl/lookup-subjects
                                  client (assoc query :first 100))))
                [:lookup-subjects (:id document)])
            (is (= (count expected)
                   (:count (eacl/count-subjects client query)))
                [:count-subjects (:id document)])))))))
