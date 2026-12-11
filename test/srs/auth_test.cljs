(ns srs.auth-test
  (:refer-clojure :exclude [test assert])
  (:require [clojure.string :as str]))

(def test (.-test (js/require "node:test")))
(def assert (js/require "node:assert/strict"))
(def fs (js/require "node:fs"))
(def JSDOM (.-JSDOM (js/require "jsdom")))
(def storage-key "sb-cloud-auth-token")

(defn pause [] (js/Promise. (fn [resolve _] (js/setTimeout resolve 40))))
(defn until [pred attempts]
  (if (or (pred) (zero? attempts))
    (js/Promise.resolve nil)
    (.then (pause) #(until pred (dec attempts)))))
(defn text [w] (.. w -document -body -textContent))
(defn button [w label]
  (some #(when (= label (.-textContent %)) %)
        (array-seq (.querySelectorAll (.-document w) "button"))))

(defn session [expired?]
  #js {:access_token "test-access-token" :refresh_token "test-refresh-token"
       :expires_in 3600
       :expires_at (if expired? 1 (+ 3600 (/ (.now js/Date) 1000)))
       :token_type "bearer"
       :user #js {:id "user-1" :email "test@example.test" :user_metadata #js {}}})

(defn response [data status]
  (js/Response. (js/JSON.stringify data)
                #js {:status status :headers #js {"Content-Type" "application/json"}}))

(defn app [{:keys [url saved fetcher timeout?]
            :or {url "https://example.test/?deck=Default"}}]
  (let [w (.-window (JSDOM. "<main id=app></main>"
                            #js {:url url :runScripts "dangerously"}))
        native-timer (.-setTimeout w)]
    (set! (.-SRS_CONFIG w)
          #js {:supabaseUrl "https://cloud.test" :supabasePublishableKey "test"})
    (doseq [[key value] [["Headers" js/Headers] ["Response" js/Response]
                         ["Request" js/Request] ["TextEncoder" js/TextEncoder]
                         ["TextDecoder" js/TextDecoder]]]
      (aset w key value))
    (when saved (.setItem (.-localStorage w) storage-key (js/JSON.stringify saved)))
    (set! (.-fetch w)
          (fn [resource options]
            (let [url (str resource)]
              (cond
                (str/includes? url "/auth/v1/")
                (if fetcher (fetcher url options)
                    (js/Promise.resolve (response (session false) 200)))
                (str/includes? url "/decks?")
                (js/Promise.resolve (response #js [#js {:name "Default"}] 200))
                :else (js/Promise.resolve (response #js [] 200))))))
    (when timeout?
      (set! (.-setTimeout w)
            (fn [f ms] (.call native-timer w f (if (= ms 10000) 5 ms)))))
    (doseq [path ["docs/js/supabase.js" "docs/js/purify.min.js" "docs/js/main.js"]]
      (.eval w (.readFileSync fs path "utf8")))
    w))

(defn main []
  (test "a successful refresh opens the cards and saves the refreshed session"
        (fn []
          (let [fresh (session false)
                w (app {:saved (session true)
                        :fetcher (fn [_ _] (js/Promise.resolve (response fresh 200)))})]
            (-> (pause)
                (.then (fn []
                         (.match assert (text w) #"total saved to your account")
                         (.equal assert (aget (js/JSON.parse (.getItem (.-localStorage w) storage-key))
                                              "expires_at")
                                 (.-expires_at fresh))))
                (.finally #(.close w))))))
  (test "initialization times out, Retry stays bounded, and a late session still opens cards"
        (fn []
          (let [complete (atom nil)
                w (app {:saved (session true) :timeout? true
                        :fetcher (fn [_ _] (js/Promise. (fn [resolve _] (reset! complete resolve))))})]
            (-> (pause)
                (.then (fn []
                         (.match assert (text w) #"Cannot reach your account")
                         (.click (button w "Retry"))
                         (pause)))
                (.then (fn []
                         (.match assert (text w) #"Cannot reach your account")
                         (@complete (response (session false) 200))
                         (pause)))
                (.then #(.match assert (text w) #"total saved to your account"))
                (.finally #(.close w))))))
  (test "a backend outage preserves stored credentials and offers Retry"
        (fn []
          (let [saved (session true)
                w (app {:saved saved
                        :fetcher (fn [_ _] (js/Promise.resolve (response #js {:message "Unavailable"} 503)))})]
            (-> (pause)
                (.then (fn []
                         (.match assert (text w) #"Cannot reach your account")
                         (.ok assert (button w "Retry"))
                         (.equal assert (.getItem (.-localStorage w) storage-key) (js/JSON.stringify saved))))
                (.finally #(.close w))))))
  (test "a signed-out visitor sees the login form without a later timeout error"
        (fn []
          (let [w (app {:timeout? true})]
            (-> (pause)
                (.then (fn []
                         (.ok assert (button w "Send sign-in link"))
                         (.doesNotMatch assert (text w) #"Cannot reach|expired")))
                (.finally #(.close w))))))
  (test "query callback errors are removed without losing the deck or management route"
        (fn []
          (let [w (app {:url "https://example.test/?deck=Default&keep=yes&error=access_denied&error_code=otp_expired#manage-decks"})]
            (-> (pause)
                (.then (fn []
                         (.match assert (text w) #"sign-in link has expired or is invalid")
                         (.equal assert (.. w -location -search) "?deck=Default&keep=yes")
                         (.equal assert (.. w -location -hash) "#manage-decks")))
                (.finally #(.close w))))))
  (test "an invalid link does not discard an existing valid session"
        (fn []
          (let [w (app {:saved (session false)
                        :url "https://example.test/?deck=Default#error=access_denied&error_code=otp_expired"})]
            (-> (pause)
                (.then (fn []
                         (.match assert (text w) #"total saved to your account")
                         (.ok assert (.getItem (.-localStorage w) storage-key))))
                (.finally #(.close w))))))
  (test "network failure preserves the session and Retry recovers the cards"
        (fn []
          (let [online? (atom false)
                saved (session true)
                w (app {:saved saved
                        :fetcher (fn [_ _]
                                   (if @online?
                                     (js/Promise.resolve (response (session false) 200))
                                     (js/Promise.reject (js/TypeError. "Failed to fetch"))))})]
            (-> (pause)
                (.then (fn []
                         (.match assert (text w) #"Cannot reach your account")
                         (.equal assert (.getItem (.-localStorage w) storage-key)
                                 (js/JSON.stringify saved))
                         (.equal assert (.querySelector (.-document w) "form.login-form") nil)
                         (reset! online? true)
                         (.click (button w "Retry"))
                         (until #(str/includes? (text w) "total saved to your account") 50)))
                (.then #(.match assert (text w) #"total saved to your account"))
                (.finally #(.close w))))))
  (test "a rejected refresh explains session expiry and offers another email link"
        (fn []
          (let [w (app {:saved (session true)
                        :fetcher (fn [_ _]
                                   (js/Promise.resolve
                                    (response #js {:code "refresh_token_not_found"
                                                   :error_code "refresh_token_not_found"
                                                   :msg "Invalid Refresh Token"} 400)))})]
            (-> (pause)
                (.then (fn []
                         (.match assert (text w) #"Your session has expired")
                         (.ok assert (button w "Send sign-in link"))
                         (.equal assert (.getItem (.-localStorage w) storage-key) nil)))
                (.finally #(.close w))))))
  (test "expired magic links explain recovery, preserve navigation, and allow another link"
        (fn []
          (let [requests (atom [])
                w (app {:url (str "https://example.test/?deck=Default&keep=yes"
                                  "#error=access_denied&error_code=otp_expired&error_description=Expired")
                        :fetcher (fn [url options]
                                   (swap! requests conj [url options])
                                   (js/Promise.resolve (response #js {} 200)))})]
            (-> (pause)
                (.then (fn []
                         (.match assert (text w) #"sign-in link has expired or is invalid")
                         (.equal assert (.. w -location -search) "?deck=Default&keep=yes")
                         (.equal assert (.. w -location -hash) "")
                         (let [form (.querySelector (.-document w) ".login-form")]
                           (set! (.-value (.querySelector form "input[type=email]")) "test@example.test")
                           (set! (.-checked (.querySelector form "input[type=checkbox]")) true)
                           (.dispatchEvent form (new (.-Event w) "submit" #js {:cancelable true})))
                         (pause)))
                (.then (fn []
                         (.match assert (text w) #"Check your email")
                         (.equal assert (count @requests) 1)))
                (.finally #(.close w)))))))
