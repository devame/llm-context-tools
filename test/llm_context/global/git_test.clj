(ns llm-context.global.git-test
  (:require [clojure.test :refer [deftest is testing]]
            [llm-context.config :as config]
            [llm-context.global.git :as git])
  (:import [java.nio.file Files FileVisitOption LinkOption Path]))

(defn- delete-tree! [^Path dir]
  (when (Files/exists dir (make-array LinkOption 0))
    (with-open [stream (Files/walk dir (make-array FileVisitOption 0))]
      (doseq [^Path p (sort-by #(.getNameCount ^Path %) >
                               (iterator-seq (.iterator stream)))]
        (Files/deleteIfExists p)))))

(defn- temp-dir [prefix]
  (Files/createTempDirectory
   prefix (make-array java.nio.file.attribute.FileAttribute 0)))

(defn- git! [dir & args]
  (let [res (git/run-git dir args)]
    (when-not (:ok? res)
      (throw (ex-info (str "git failed: " (pr-str args) " -> " (:stderr res))
                      res)))
    (:stdout res)))

(defn- init-repo! [^Path dir]
  (git! dir "init" "-b" "main")
  (git! dir "config" "user.name" "Test User")
  (git! dir "config" "user.email" "test@example.com")
  (git! dir "config" "commit.gpgsign" "false")
  dir)

(deftest remote-url-normalization-unifies-ssh-scp-and-https
  (is (= "github.com/devame/ibm-cl-viz"
         (git/normalize-remote-url "git@github.com:devame/IBM-CL-Viz.git")))
  (is (= "github.com/devame/ibm-cl-viz"
         (git/normalize-remote-url "https://github.com/devame/ibm-cl-viz/")))
  (is (= "github.com/devame/ibm-cl-viz"
         (git/normalize-remote-url "ssh://git@github.com:22/devame/IBM-CL-Viz.git")))
  (is (= "example.com:2222/team/repo"
         (git/normalize-remote-url "ssh://git@example.com:2222/team/repo.git"))))

(deftest repo-id-resolution-hierarchy
  (let [tmp (temp-dir "llm-context-git-id-")]
    (try
      (let [bare (.resolve tmp "remote.git")
            c1 (.resolve tmp "clone-ssh")
            c2 (.resolve tmp "clone-https")
            no-remote-a (.resolve tmp "local-a")
            no-remote-b (.resolve tmp "local-b")
            plain (.resolve tmp "plain-dir")]
        (Files/createDirectories bare (make-array java.nio.file.attribute.FileAttribute 0))
        (Files/createDirectories c1 (make-array java.nio.file.attribute.FileAttribute 0))
        (Files/createDirectories c2 (make-array java.nio.file.attribute.FileAttribute 0))
        (Files/createDirectories no-remote-a (make-array java.nio.file.attribute.FileAttribute 0))
        (Files/createDirectories plain (make-array java.nio.file.attribute.FileAttribute 0))

        (init-repo! c1)
        (Files/createDirectories (.resolve c1 "src") (make-array java.nio.file.attribute.FileAttribute 0))
        (spit (str (.resolve c1 "src/a.clj")) "(ns a)\n(defn f [] 1)\n")
        (git! c1 "add" ".")
        (git! c1 "commit" "-m" "init")

        ;; Configure matching canonical remote URLs (SCP vs ssh:// style against same host/path).
        (git! c1 "remote" "add" "origin" "git@github.com:devame/Sample-Repo.git")
        (git! tmp "clone" (str c1) (str c2))
        (git! c2 "remote" "set-url" "origin" "https://github.com/devame/sample-repo/")

        (testing "SSH and HTTPS remotes produce identical canonical repo-id"
          (let [id1 (git/resolve-repo-id c1 nil)
                id2 (git/resolve-repo-id c2 nil)]
            (is (= :remote (:source id1)))
            (is (= (:repo-id id1) (:repo-id id2)))))

        (testing "Explicit repo-id override wins and rejects invalid IDs"
          (let [ovr (git/resolve-repo-id c1 "custom.repo_1")]
            (is (= :explicit (:source ovr)))
            (is (= "custom.repo_1" (:repo-id ovr))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                #"Invalid repo-id"
                                (git/resolve-repo-id c1 "bad/repo"))))

        (testing "Local clone without remote falls back to root commit SHA"
          (git! tmp "clone" (str c1) (str no-remote-a))
          (git! no-remote-a "remote" "remove" "origin")
          (git! tmp "clone" (str no-remote-a) (str no-remote-b))
          (git! no-remote-b "remote" "remove" "origin")
          (let [ra (git/resolve-repo-id no-remote-a nil)
                rb (git/resolve-repo-id no-remote-b nil)]
            (is (= :root-commit (:source ra)))
            (is (= (:repo-id ra) (:repo-id rb)))))

        (testing "Non-git directory falls back to directory realpath"
          (let [rp (git/resolve-repo-id plain nil)]
            (is (= :directory (:source rp)))
            (is (= "working-tree" (git/resolve-target-base-sha plain :auto))))))
      (finally
        (delete-tree! tmp)))))

(deftest base-selection-and-delta-computation
  (let [tmp (temp-dir "llm-context-git-delta-")]
    (try
      (let [repo (.resolve tmp "repo")
            settings (config/defaults)]
        (Files/createDirectories (.resolve repo "src")
                                 (make-array java.nio.file.attribute.FileAttribute 0))
        (init-repo! repo)
        (spit (str (.resolve repo "src/a.clj")) "(ns a)\n(defn fa [] 1)\n")
        (spit (str (.resolve repo "src/b.clj")) "(ns b)\n(defn fb [] 2)\n")
        (git! repo "add" ".")
        (git! repo "commit" "-m" "c1")
        (let [sha1 (git/head-sha repo)]
          (spit (str (.resolve repo "src/c.clj")) "(ns c)\n(defn fc [] 3)\n")
          (git! repo "add" ".")
          (git! repo "commit" "-m" "c2")
          (let [sha2 (git/head-sha repo)]
            (spit (str (.resolve repo "src/d.clj")) "(ns d)\n(defn fd [] 4)\n")
            (git! repo "add" ".")
            (git! repo "commit" "-m" "c3")
            (let [sha3 (git/head-sha repo)]
              (testing "select-best-base prefers exact HEAD, then nearest ancestor"
                (is (= {:base-sha sha3 :match :exact}
                       (select-keys (git/select-best-base repo [sha1 sha2 sha3] settings)
                                    [:base-sha :match])))
                (is (= {:base-sha sha2 :match :ancestor :changed-count 1}
                       (git/select-best-base repo [sha1 sha2] settings)))
                (is (= {:base-sha sha1 :match :ancestor :changed-count 2}
                       (git/select-best-base repo [sha1] settings)))
                (is (nil? (git/select-best-base
                           repo [sha1]
                           (assoc-in settings [:global :overlay-max-files] 1)))))))))

      (let [repo2 (.resolve tmp "repo-delta")
            settings (config/defaults)]
        (Files/createDirectories (.resolve repo2 "src")
                                 (make-array java.nio.file.attribute.FileAttribute 0))
        (init-repo! repo2)
        (spit (str (.resolve repo2 "src/keep.clj")) "(ns keep)\n(defn k [] 1)\n")
        (spit (str (.resolve repo2 "src/mod.clj")) "(ns mod)\n(defn m [] 1)\n")
        (spit (str (.resolve repo2 "src/del.clj")) "(ns del)\n(defn d [] 1)\n")
        (spit (str (.resolve repo2 "src/old.clj")) "(ns old)\n(defn o [] 1)\n")
        (git! repo2 "add" ".")
        (git! repo2 "commit" "-m" "base")
        (let [base-sha (git/head-sha repo2)
              clean-delta (git/workspace-delta repo2 base-sha settings)]
          (is (= 0 (:changed-count clean-delta)))
          (spit (str (.resolve repo2 "README.md")) "# ignored non-source\n")
          (is (= 0 (:changed-count (git/workspace-delta repo2 base-sha settings))))

          ;; Modify, delete, add untracked, rename via git mv
          (spit (str (.resolve repo2 "src/mod.clj")) "(ns mod)\n(defn m [] 2)\n")
          (Files/delete (.resolve repo2 "src/del.clj"))
          (spit (str (.resolve repo2 "src/new_untracked.clj")) "(ns new-untracked)\n(defn n [] 3)\n")
          (git! repo2 "mv" "src/old.clj" "src/renamed.clj")
          (let [d1 (git/workspace-delta repo2 base-sha settings)]
            (is (= ["src/new_untracked.clj" "src/renamed.clj"] (:added d1)))
            (is (= ["src/mod.clj"] (:modified d1)))
            (is (= ["src/del.clj" "src/old.clj"] (:deleted d1)))
            (is (= 5 (:changed-count d1)))
            ;; Updating dirty content changes fingerprint
            (spit (str (.resolve repo2 "src/mod.clj")) "(ns mod)\n(defn m [] 999)\n")
            (let [d2 (git/workspace-delta repo2 base-sha settings)]
              (is (not= (:fingerprint d1) (:fingerprint d2)))))))
      (finally
        (delete-tree! tmp)))))

(deftest extract-tree-handles-large-zip-central-directory
  (let [tmp (temp-dir "llm-context-git-archive-")
        repo (.resolve tmp "large-repo")
        src (.resolve repo "src")
        extracted (atom nil)]
    (try
      (Files/createDirectories src (make-array java.nio.file.attribute.FileAttribute 0))
      (init-repo! repo)
      (doseq [i (range 1200)]
        (spit (str (.resolve src (format "f%04d.clj" i)))
              (format "(ns f%04d)\n(defn v [] %d)\n" i i)))
      (git! repo "add" ".")
      (git! repo "commit" "-m" "1200 files")
      (let [sha (git/head-sha repo)
            out (git/extract-tree-to-temp! repo sha)]
        (reset! extracted out)
        (is (= "(ns f0000)\n(defn v [] 0)\n"
               (slurp (str (.resolve out "src/f0000.clj")))))
        (is (= "(ns f1199)\n(defn v [] 1199)\n"
               (slurp (str (.resolve out "src/f1199.clj"))))))
      (finally
        (when-let [out @extracted]
          (delete-tree! out))
        (delete-tree! tmp)))))
