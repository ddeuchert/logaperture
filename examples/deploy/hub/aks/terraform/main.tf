# Copyright 2026 David Deuchert
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# The Key Vault side of LogAperture Hub on AKS (https://logaperture.org/deploy/hub/#on-aks): the hub's
# keys and join token, as for a VM, and an identity that the hub's pod uses through workload identity
# to read them with the Secrets Store CSI driver. Nothing secret is in Terraform's state.
# The cluster needs its OIDC issuer and the azure-keyvault-secrets-provider add-on.

terraform {
  required_version = ">= 1.11"
  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.40"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.7"
    }
    time = {
      source  = "hashicorp/time"
      version = "~> 0.13"
    }
  }
}

provider "azurerm" {
  features {}
  # The subscription comes from ARM_SUBSCRIPTION_ID, or az's current one.
}

variable "resource_group_name" {
  type        = string
  description = "The resource group for the vault and the identity."
}

variable "location" {
  type        = string
  description = "The Azure region."
}

variable "name" {
  type        = string
  description = "The hub's name, as logctl and the instances show it; also the prefix of its resources."
  default     = "prod-hub"
}

variable "key_vault_name" {
  type        = string
  description = "A new Key Vault for the hub's keys and token: 3 to 24 letters, digits and hyphens, unique in Azure."
}

variable "oidc_issuer_url" {
  type        = string
  description = "The cluster's OIDC issuer: az aks show --query oidcIssuerProfile.issuerUrl."
}

variable "namespace" {
  type        = string
  description = "The hub's namespace."
  default     = "logaperture-hub"
}

variable "join_token_version" {
  type        = number
  description = "Raise it to write a new join token."
  default     = 1
}

data "azurerm_client_config" "current" {}

# --8<-- [start:vault]
resource "azurerm_key_vault" "hub" {
  name                       = var.key_vault_name
  resource_group_name        = var.resource_group_name
  location                   = var.location
  tenant_id                  = data.azurerm_client_config.current.tenant_id
  sku_name                   = "standard"
  rbac_authorization_enabled = true
  purge_protection_enabled   = true
  soft_delete_retention_days = 90
}

# Whoever runs Terraform makes the keys and the token.
resource "azurerm_role_assignment" "deployer" {
  scope                = azurerm_key_vault.hub.id
  role_definition_name = "Key Vault Administrator"
  principal_id         = data.azurerm_client_config.current.object_id
}

# A new role assignment can take a few minutes to reach Key Vault; without the wait, the first apply
# can fail with 403 Forbidden.
resource "time_sleep" "deployer_role" {
  create_duration = "90s"
  depends_on      = [azurerm_role_assignment.deployer]
}

# The hub's key and its spare, made inside Key Vault: their private keys never pass through Terraform.
# No automatic renewal: a new key has a new pin, which every instance would have to learn first.
resource "azurerm_key_vault_certificate" "key" {
  for_each     = toset(["hub", "hub-spare"])
  name         = each.key
  key_vault_id = azurerm_key_vault.hub.id

  certificate_policy {
    issuer_parameters {
      name = "Self"
    }
    key_properties {
      exportable = true
      key_type   = "EC"
      curve      = "P-256"
      reuse_key  = true
    }
    secret_properties {
      content_type = "application/x-pkcs12"
    }
    x509_certificate_properties {
      subject            = "CN=${var.name}"
      validity_in_months = 120
      key_usage          = ["digitalSignature"]
    }
  }
  depends_on = [time_sleep.deployer_role]
}

# The join token, written once. Ephemeral and write-only: it is never in Terraform's plan or state.
ephemeral "random_password" "join_token" {
  length  = 43
  special = false
}

resource "azurerm_key_vault_secret" "join_tokens" {
  name             = "join-tokens"
  key_vault_id     = azurerm_key_vault.hub.id
  value_wo         = ephemeral.random_password.join_token.result
  value_wo_version = var.join_token_version
  depends_on       = [time_sleep.deployer_role]
}
# --8<-- [end:vault]

# --8<-- [start:identity]
# The hub's pod reads the hub's key and the join token, and nothing else: not the spare. Its service
# account, logaperture-hub, is trusted through the cluster's OIDC issuer; no secret is stored for it.
resource "azurerm_user_assigned_identity" "hub" {
  name                = "${var.name}-identity"
  resource_group_name = var.resource_group_name
  location            = var.location
}

resource "azurerm_federated_identity_credential" "hub" {
  name                = "${var.name}-pod"
  resource_group_name = var.resource_group_name
  parent_id           = azurerm_user_assigned_identity.hub.id
  issuer              = var.oidc_issuer_url
  subject             = "system:serviceaccount:${var.namespace}:logaperture-hub"
  audience            = ["api://AzureADTokenExchange"]
}

resource "azurerm_role_assignment" "hub_reads" {
  for_each = {
    # A certificate's private key is read from the secret of the same name, not the certificate.
    key   = "${azurerm_key_vault.hub.id}/secrets/${azurerm_key_vault_certificate.key["hub"].name}"
    token = azurerm_key_vault_secret.join_tokens.resource_versionless_id
  }
  scope                = each.value
  role_definition_name = "Key Vault Secrets User"
  principal_id         = azurerm_user_assigned_identity.hub.principal_id
}
# --8<-- [end:identity]

# For the SecretProviderClass and the service account.
output "client_id" {
  value = azurerm_user_assigned_identity.hub.client_id
}

output "tenant_id" {
  value = data.azurerm_client_config.current.tenant_id
}

output "key_vault_name" {
  value = azurerm_key_vault.hub.name
}

# Public certificates, for working out the pins (the guide shows how).
output "hub_certificate" {
  value = azurerm_key_vault_certificate.key["hub"].certificate_data_base64
}

output "hub_spare_certificate" {
  value = azurerm_key_vault_certificate.key["hub-spare"].certificate_data_base64
}
