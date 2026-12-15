(ns eacl.relationships.control-entity-contract
  "EACL's own control entities (schema, relations, permission expressions,
  backend metadata, the wildcard subject) share `:eacl/id` with application
  objects. With the default codec none of them may be named as a public
  object by any operation. Shared by every backend."
  (:require [#?(:clj clojure.test :cljs cljs.test) :refer [is testing]]
            [clojure.string :as str]
            [eacl.core :as eacl]))

(def schema
  "definition user {}
   definition document {
     relation viewer: user | user:*
     relation editor: user
     permission view = viewer + editor
   }")

(defn- outcome [f]
  (try
    (let [result (f)]
      (if (map? result)
        (or (some->> (:data result) (mapv :id)) result)
        result))
    (catch #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo) error
      (:type (ex-data error)))))

(defn check!
  "`create-objects!` creates application entities by `:eacl/id`; `eacl-ids`
  returns every `:eacl/id` in the client's current database."
  [client create-objects! eacl-ids]
  (eacl/write-schema! client schema)
  (create-objects! ["u" "d"])
  (let [user (eacl/spice-object :user "u")
        document (eacl/spice-object :document "d")]
    (eacl/create-relationships!
     client [(eacl/->Relationship (eacl/spice-object :user "*") :viewer document)])
    (let [ids-before (set (eacl-ids))
          control-ids (sort (disj ids-before "u" "d"))]
      (is (some #{"schema-string"} control-ids))
      (is (some #(str/starts-with? % "eacl.relation:") control-ids))
      (is (some #{"eacl.wildcard-subject"} control-ids))
      (doseq [id control-ids
              :let [as-user (eacl/spice-object :user id)
                    as-document (eacl/spice-object :document id)]]
        (testing id
          (is (= :eacl/unknown-object
                 (outcome #(eacl/create-relationship! client (eacl/->Relationship as-user :editor document)))))
          (is (= :eacl/unknown-object
                 (outcome #(eacl/create-relationship! client (eacl/->Relationship user :editor as-document)))))
          (is (false? (eacl/can? client as-user :view document)))
          (is (false? (eacl/can? client user :view as-document)))
          (is (contains? #{[] :eacl/unknown-object}
                         (outcome #(eacl/lookup-resources client {:subject as-user :permission :view
                                                                  :resource/type :document}))))
          (is (contains? #{[] :eacl/unknown-object}
                         (outcome #(eacl/lookup-subjects client {:resource as-document :permission :view
                                                                 :subject/type :user}))))
          (is (contains? #{[] :eacl/unknown-object}
                         (outcome #(eacl/read-relationships client {:subject/type :user :subject/id id}))))
          (is (contains? #{[] :eacl/unknown-object}
                         (outcome #(eacl/read-relationships client {:resource/type :document :resource/id id}))))
          (is (contains? #{0 :eacl/unknown-object}
                         (let [result (outcome #(eacl/delete-object! client as-user))]
                           (if (map? result) (:retracted-datoms result) result))))))
      (is (= ids-before (set (eacl-ids))) "no control entity was created or removed")
      (is (true? (eacl/can? client user :view document)) "the wildcard grant survives"))))
