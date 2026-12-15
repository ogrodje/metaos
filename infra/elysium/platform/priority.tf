# Pods' priorities. A pod without a PriorityClass is at 0, as MetaOS's, Postgres' and the rest are (there's no global
# default); metaos-background is below them, for work that can wait and be done again: Clipper's renders
# (k8s/base/deployment-clipper.yaml), whose worker is MetaOS's but heavy. When a node needs room for a pod at 0, e.g.
# MetaOS's rollout, the scheduler evicts one of these, and Temporal runs its render again once there's room; they never
# evict anything themselves. Cluster-wide, so it's here rather than in k8s/, whose deployer may change only
# metaos-prod; applied before the first deploy whose pods name it, which Kubernetes doesn't make without it
resource "kubernetes_priority_class_v1" "metaos_background" {
  metadata {
    name = "metaos-background"
  }

  value             = -100
  preemption_policy = "Never"
  global_default    = false
  description       = "Work that can wait and be done again, e.g. Clipper's renders: evicted first, evicting nothing"
}
