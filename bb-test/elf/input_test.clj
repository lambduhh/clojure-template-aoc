(ns elf.input-test
  "Runs under babashka: bb test-bb. No network; a stub stands in for the HTTP client."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [elf.input :as input]))

(defn- stub
  "A client that records each request in `calls` and answers with `response`."
  [calls response]
  (fn [req] (swap! calls conj req) response))

(defn- setup [session]
  (let [dir  (str (fs/create-temp-dir))
        auth (str (fs/path dir "auth.edn"))]
    (when session (input/store-session! auth 2025 session))
    {:dir (str (fs/path dir "inputs")) :sessions-file auth :year 2025 :day 3}))

(deftest saves-a-200-response
  (let [calls (atom [])
        opts  (setup "abc123")
        out   (input/fetch! (assoc opts :client (stub calls {:status 200 :body "1 2 3\n"})))]
    (is (= :saved (:result out)))
    (is (= "1 2 3\n" (slurp (:path out))))
    (is (re-find #"inputs/day03\.txt$" (:path out)))
    (testing "the request"
      (let [req (first @calls)]
        (is (= "https://adventofcode.com/2025/day/3/input" (str (:uri req))))
        (is (= "session=abc123" (get-in req [:headers "Cookie"])))
        ;; Advent of Code asks automated tools to say who to contact.
        (is (re-find #"github\.com/lambduhh/clojure-template-aoc" (get-in req [:headers "User-Agent"])))))))

(deftest error-responses-are-not-saved
  (doseq [status [400 404 500]]
    (let [opts (setup "abc123")
          out  (input/fetch! (assoc opts :client (stub (atom []) {:status status :body "Please log in"})))]
      (is (= {:result :http-error :status status} (select-keys out [:result :status])))
      (is (not (fs/exists? (input/input-path (:dir opts) 3)))))))

(deftest an-existing-input-is-not-fetched-again
  (let [calls (atom [])
        opts  (setup "abc123")]
    (fs/create-dirs (:dir opts))
    (spit (input/input-path (:dir opts) 3) "mine")
    (is (= :already-saved (:result (input/fetch! (assoc opts :client (stub calls {:status 200 :body "new"}))))))
    (is (empty? @calls))
    (is (= "mine" (slurp (input/input-path (:dir opts) 3))))))

(deftest no-session-means-no-request
  (when-not (System/getenv "AOC_SESSION")
    (let [calls (atom [])]
      (is (= :no-session (:result (input/fetch! (assoc (setup nil) :client (stub calls {:status 200}))))))
      (is (empty? @calls)))))

(deftest session-values-that-could-inject-headers-are-rejected
  (is (input/valid-session? "53616c7465645f5f"))
  (doseq [bad ["" " " "abc; admin=1" "abc\r\nX-Evil: 1" "a b" "a,b" "\"quoted\"" nil]]
    (is (not (input/valid-session? bad)) (pr-str bad))))

(deftest the-session-file-is-owner-only
  (when-not (fs/windows?)
    (let [{auth :sessions-file} (setup "abc123")]
      (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions auth))))
      (is (= {2025 "abc123"} (input/read-sessions auth))))))

(deftest days-and-years
  (is (every? input/valid-day? [1 12 25]))
  (is (not-any? input/valid-day? [0 26 -1 "3" nil]))
  (is (input/valid-year? 2015))
  (is (not-any? input/valid-year? [2014 (inc (input/current-year)) nil])))
