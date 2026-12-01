variable "postgres_instances" {
  description = "main-cluster's instances: a primary and replicas, which take over in seconds when it fails. On the one platform node, so a replica covers a crashed pod; a lost node is covered by the volumes, which are Vultr's block storage and move to the next"
  type        = number
  default     = 2
}

variable "postgres_storage_size" {
  description = "Each instance's volume, Vultr NVMe block storage. It grows in place (CNPG resizes the PVCs), never shrinks"
  type        = string
  default     = "10Gi"
}
