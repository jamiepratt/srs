(ns srs.cloud
  (:require [clojure.string :as str]))

(def config (or (aget js/window "SRS_CONFIG") #js {}))
(def url (aget config "supabaseUrl"))
(def publishable-key (aget config "supabasePublishableKey"))

(defn configured? []
  (and (string? url) (not= "" url)
       (string? publishable-key) (not= "" publishable-key)))

(defn consume-link-error! []
  (let [location (js/URL. (.-href js/location))
        query (.-searchParams location)
        fragment (js/URLSearchParams. (subs (.-hash location) 1))
        error-keys ["error" "error_code" "error_description"]
        failed? (some #(or (.has query %) (.has fragment %)) error-keys)]
    (when failed?
      (doseq [key error-keys]
        (.delete query key)
        (.delete fragment key))
      (when (some #(.has (js/URLSearchParams. (subs (.-hash location) 1)) %) error-keys)
        (set! (.-hash location) (.toString fragment)))
      (.replaceState js/history nil "" (.-href location))
      :link-expired)))

(defonce auth-problem (atom (when (configured?) (consume-link-error!))))

(defn auth-error-kind [error]
  (if (or (#{"refresh_token_not_found" "refresh_token_already_used"
             "session_expired" "session_not_found" "invalid_grant"}
           (aget error "code"))
          (#{401 403} (aget error "status")))
    :expired
    :unavailable))

(defn monitored-fetch [resource options]
  (let [auth? (str/starts-with? (str resource) (str url "/auth/v1/token"))]
    (-> (js/fetch resource options)
        (.then (fn [response]
                 (if (and auth? (not (.-ok response)))
                   (-> (.json (.clone response))
                       (.then (fn [error]
                                (aset error "status" (.-status response))
                                (reset! auth-problem (auth-error-kind error))
                                response)
                              (fn [_]
                                (reset! auth-problem (auth-error-kind #js {:status (.-status response)}))
                                response)))
                   response))
               (fn [error]
                 (when auth? (reset! auth-problem :unavailable))
                 (throw error))))))

(defonce client
  (when (configured?)
    (js-invoke js/supabase "createClient" url publishable-key
               #js {:global #js {:fetch monitored-fetch}
                    :auth #js {:persistSession true
                               :autoRefreshToken true
                               :detectSessionInUrl true}})))

(defn listen-auth! [handler]
  ;; INITIAL_SESSION reports null for both a missing session and a failed
  ;; refresh. Observe only token-request failures to retain that distinction.
  (add-watch auth-problem ::auth-errors
             (fn [_ _ _ problem]
               (when problem
                 (js/setTimeout #(when (= problem @auth-problem)
                                   (handler nil problem)) 0))))
  (js-invoke (aget client "auth") "onAuthStateChange"
             (fn [event session]
               (when (#{"INITIAL_SESSION" "SIGNED_IN" "SIGNED_OUT"
                        "TOKEN_REFRESHED" "USER_UPDATED"} event)
                 (let [user (some-> session (aget "user"))]
                   (when user (reset! auth-problem nil))
                   (js/setTimeout #(handler user @auth-problem) 0))))))

(defn session! []
  (js-invoke (aget client "auth") "getSession"))

(defn sign-in! [email]
  (js-invoke (aget client "auth") "signInWithOtp"
             #js {:email email
                  :options #js {:emailRedirectTo
                                (str (.-origin js/location)
                                     (.-pathname js/location))}}))

(defn sign-out! []
  (js-invoke (aget client "auth") "signOut"))

(defn delete-account! []
  (js-invoke client "rpc" "delete_account"))

(defn list-cards! [offset]
  (let [table (js-invoke client "from" "cards")
        query (js-invoke table "select"
                         "id,front,back,notes,deck,schedule,reviews,revision")
        ordered (js-invoke query "order" "created_at" #js {:ascending true})]
    (js-invoke ordered "range" offset (+ offset 999))))

(defn insert-cards! [rows]
  (let [table (js-invoke client "from" "cards")
        query (js-invoke table "insert" (clj->js rows))]
    (js-invoke query "select" "id,front,back,notes,deck,schedule,reviews,revision")))

(defn update-card! [id revision fields]
  (let [table (js-invoke client "from" "cards")
        query (js-invoke table "update" (clj->js fields))
        by-id (js-invoke query "eq" "id" id)
        by-revision (js-invoke by-id "eq" "revision" revision)]
    (js-invoke by-revision "select"
               "id,front,back,notes,deck,schedule,reviews,revision")))

(defn delete-card! [id revision]
  (let [table (js-invoke client "from" "cards")
        query (js-invoke table "delete")
        by-id (js-invoke query "eq" "id" id)
        by-revision (js-invoke by-id "eq" "revision" revision)]
    (js-invoke by-revision "select" "id")))

(defn list-decks! []
  (let [table (js-invoke client "from" "decks")
        query (js-invoke table "select" "name")]
    (js-invoke query "order" "name" #js {:ascending true})))

(defn insert-deck! [user-id name]
  (let [table (js-invoke client "from" "decks")
        query (js-invoke table "insert" #js [#js {:user_id user-id :name name}])]
    (js-invoke query "select" "name")))

(defn rename-deck! [old-name new-name]
  (js-invoke client "rpc" "rename_deck"
             #js {:old_name old-name :new_name new-name}))

(defn delete-deck! [name]
  (js-invoke client "rpc" "delete_deck" #js {:deck_name name}))

(defn merge-decks! [source target]
  (js-invoke client "rpc" "merge_decks"
             #js {:source_name source :target_name target}))

(defn shared-decks! []
  (js-invoke client "rpc" "shared_deck_catalog"))

(defn copy-shared-deck! [owner source target schedule]
  (js-invoke client "rpc" "copy_shared_deck"
             #js {:source_owner owner :source_name source
                  :target_name target :new_schedule (clj->js schedule)}))

(defn error-message [result]
  (some-> result (aget "error") (aget "message")))

(defn result-rows [result]
  (js->clj (aget result "data") :keywordize-keys true))
