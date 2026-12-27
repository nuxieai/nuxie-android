package ai.nuxie.sdk.customdata

import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncPublished
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SdkCustomDataModelsTest {

    @Test
    fun accessPolicyAndTypeKindWireMappingsFailClosed() {
        assertEquals("sdk_customer_read", SdkCustomRecordAccessPolicy.SDK_CUSTOMER_READ.wireValue)
        assertEquals("sdk_public_read", SdkCustomRecordAccessPolicy.SDK_PUBLIC_READ.wireValue)
        assertEquals(
            SdkCustomRecordAccessPolicy.SDK_CUSTOMER_READ,
            SdkCustomRecordAccessPolicy.fromWireValue("sdk_customer_read"),
        )
        assertEquals(
            SdkCustomRecordAccessPolicy.SDK_PUBLIC_READ,
            SdkCustomRecordAccessPolicy.fromWireValue("sdk_public_read"),
        )
        assertNull(SdkCustomRecordAccessPolicy.fromWireValue("private"))
        assertNull(SdkCustomRecordAccessPolicy.fromWireValue("app_read"))
        assertNull(SdkCustomRecordAccessPolicy.fromWireValue(""))
        assertNull(SdkCustomRecordAccessPolicy.fromWireValue(null))

        assertEquals("metafield", SdkCustomTypeKind.METAFIELD.wireValue)
        assertEquals("metaobject", SdkCustomTypeKind.METAOBJECT.wireValue)
        assertEquals(SdkCustomTypeKind.METAFIELD, SdkCustomTypeKind.fromWireValue("metafield"))
        assertEquals(SdkCustomTypeKind.METAOBJECT, SdkCustomTypeKind.fromWireValue("metaobject"))
        assertNull(SdkCustomTypeKind.fromWireValue("other"))
    }

    @Test
    fun publicCustomDataJsonRoundTripPreservesSnakeCaseValuesAndAllFieldTypes() {
        val rawJson = """
            {
              "definitions": [
                {
                  "id": "ctd_pub_metaobj",
                  "kind": "metaobject",
                  "targetEntityKind": null,
                  "namespace": "marketing",
                  "handle": "promo_banner",
                  "schemaVersion": 2,
                  "fieldsSchema": [
                    {
                      "key": "banner_title",
                      "label": "Banner Title",
                      "required": true,
                      "indexed": false,
                      "type": { "kind": "scalar", "scalar": "string" },
                      "helpText": "Displayed on home screen"
                    },
                    {
                      "key": "placement_slot",
                      "label": "Slot",
                      "required": false,
                      "indexed": true,
                      "type": { "kind": "enum", "values": ["hero", "footer"] }
                    },
                    {
                      "key": "linked_product",
                      "label": "Product",
                      "required": false,
                      "indexed": false,
                      "type": { "kind": "ref", "target": "product" }
                    },
                    {
                      "key": "tag_list",
                      "label": "Tags",
                      "required": false,
                      "indexed": false,
                      "type": { "kind": "list", "element": { "kind": "scalar", "scalar": "string" } }
                    }
                  ],
                  "accessPolicy": "sdk_public_read"
                },
                {
                  "id": "ctd_cust_mf",
                  "kind": "metafield",
                  "targetEntityKind": "customer",
                  "namespace": "prefs",
                  "handle": "saved_theme",
                  "schemaVersion": 1,
                  "fieldsSchema": [
                    {
                      "key": "theme_name",
                      "label": "Theme Name",
                      "required": true,
                      "indexed": false,
                      "type": { "kind": "scalar", "scalar": "string" }
                    }
                  ],
                  "accessPolicy": "sdk_customer_read"
                }
              ],
              "publicRecords": [
                {
                  "id": "rec_pub_1",
                  "definitionId": "ctd_pub_metaobj",
                  "definitionSchemaVersion": 2,
                  "namespace": "marketing",
                  "handle": "promo_banner",
                  "recordKind": "metaobject",
                  "targetEntityKind": null,
                  "targetEntityId": null,
                  "recordHandle": "spring_sale",
                  "values": {
                    "banner_title": "Spring Sale",
                    "discount_pct": 25,
                    "weight_score": 0.75,
                    "is_featured": true,
                    "empty_note": null,
                    "tag_list": ["seasonal", "vip_offer"],
                    "nested_meta": {
                      "cta_label": "Upgrade now",
                      "max_impressions": 3
                    }
                  },
                  "revision": 4
                }
              ]
            }
        """.trimIndent()

        val decoded = SdkPublicCustomData.fromJsonString(rawJson)
        assertEquals(2, decoded.definitions.size)
        assertEquals(1, decoded.publicRecords.size)

        val def = decoded.definitions[0]
        assertEquals("ctd_pub_metaobj", def.id)
        assertEquals(SdkCustomTypeKind.METAOBJECT, def.kind)
        assertNull(def.targetEntityKind)
        assertEquals("marketing", def.namespace)
        assertEquals("promo_banner", def.handle)
        assertEquals(2, def.schemaVersion)
        assertEquals(SdkCustomRecordAccessPolicy.SDK_PUBLIC_READ, def.accessPolicy)
        assertEquals(4, def.fieldsSchema.size)
        assertEquals(SdkCustomFieldType.Scalar("string"), def.fieldsSchema[0].type)
        assertEquals("Displayed on home screen", def.fieldsSchema[0].helpText)
        assertEquals(SdkCustomFieldType.Enum(listOf("hero", "footer")), def.fieldsSchema[1].type)
        assertEquals(SdkCustomFieldType.Ref(target = "product"), def.fieldsSchema[2].type)
        assertEquals(
            SdkCustomFieldType.ListType(SdkCustomFieldType.Scalar("string")),
            def.fieldsSchema[3].type,
        )

        val rec = decoded.publicRecords[0]
        assertEquals("rec_pub_1", rec.id)
        assertEquals("spring_sale", rec.recordHandle)
        assertEquals("Spring Sale", rec.values["banner_title"])
        assertEquals(25L, rec.values["discount_pct"])
        assertEquals(0.75, rec.values["weight_score"])
        assertEquals(true, rec.values["is_featured"])
        assertTrue(rec.values.containsKey("empty_note"))
        assertNull(rec.values["empty_note"])
        assertEquals(listOf("seasonal", "vip_offer"), rec.values["tag_list"])
        @Suppress("UNCHECKED_CAST")
        val nested = rec.values["nested_meta"] as Map<String, Any?>
        assertEquals("Upgrade now", nested["cta_label"])
        assertEquals(3L, nested["max_impressions"])

        // Round-trip through toJsonString -> fromJsonString preserves equality.
        val reencoded = decoded.toJsonString()
        val reparsed = SdkPublicCustomData.fromJsonString(reencoded)
        assertEquals(decoded, reparsed)
    }

    @Test
    fun publicCustomDataDefenseInDepthFiltersPrivateAppReadAndCustomerRecords() {
        val rawJson = """
            {
              "definitions": [
                {
                  "id": "def_private",
                  "kind": "metaobject",
                  "targetEntityKind": null,
                  "namespace": "internal",
                  "handle": "secret_cfg",
                  "schemaVersion": 1,
                  "fieldsSchema": [
                    { "key": "token", "label": "Token", "type": { "kind": "scalar", "scalar": "string" } }
                  ],
                  "accessPolicy": "private"
                },
                {
                  "id": "def_app_read",
                  "kind": "metafield",
                  "targetEntityKind": "app",
                  "namespace": "internal",
                  "handle": "app_cfg",
                  "schemaVersion": 1,
                  "fieldsSchema": [
                    { "key": "flag", "label": "Flag", "type": { "kind": "scalar", "scalar": "boolean" } }
                  ],
                  "accessPolicy": "app_read"
                },
                {
                  "id": "def_customer",
                  "kind": "metafield",
                  "targetEntityKind": "customer",
                  "namespace": "prefs",
                  "handle": "saved_theme",
                  "schemaVersion": 1,
                  "fieldsSchema": [
                    { "key": "theme_id", "label": "Theme", "type": { "kind": "scalar", "scalar": "string" } }
                  ],
                  "accessPolicy": "sdk_customer_read"
                },
                {
                  "id": "def_public",
                  "kind": "metafield",
                  "targetEntityKind": "app",
                  "namespace": "config",
                  "handle": "announcement",
                  "schemaVersion": 1,
                  "fieldsSchema": [
                    { "key": "message_text", "label": "Message", "type": { "kind": "scalar", "scalar": "string" } }
                  ],
                  "accessPolicy": "sdk_public_read"
                },
                {
                  "id": "def_public_customer_mf",
                  "kind": "metafield",
                  "targetEntityKind": "customer",
                  "namespace": "bad",
                  "handle": "cust_pub",
                  "schemaVersion": 1,
                  "fieldsSchema": [
                    { "key": "email", "label": "Email", "type": { "kind": "scalar", "scalar": "string" } }
                  ],
                  "accessPolicy": "sdk_public_read"
                }
              ],
              "publicRecords": [
                {
                  "id": "rec_public_customer_mf_leaked",
                  "definitionId": "def_public_customer_mf",
                  "definitionSchemaVersion": 1,
                  "namespace": "bad",
                  "handle": "cust_pub",
                  "recordKind": "metafield",
                  "targetEntityKind": "customer",
                  "targetEntityId": "cust_1",
                  "recordHandle": null,
                  "values": { "email": "leaked@example.com" },
                  "revision": 1
                },
                {
                  "id": "rec_private",
                  "definitionId": "def_private",
                  "definitionSchemaVersion": 1,
                  "namespace": "internal",
                  "handle": "secret_cfg",
                  "recordKind": "metaobject",
                  "targetEntityKind": null,
                  "targetEntityId": null,
                  "recordHandle": null,
                  "values": { "token": "leaked" },
                  "revision": 1
                },
                {
                  "id": "rec_customer_leaked",
                  "definitionId": "def_customer",
                  "definitionSchemaVersion": 1,
                  "namespace": "prefs",
                  "handle": "saved_theme",
                  "recordKind": "metafield",
                  "targetEntityKind": "customer",
                  "targetEntityId": "cust_1",
                  "recordHandle": null,
                  "values": { "theme_id": "dark" },
                  "revision": 1
                },
                {
                  "id": "rec_orphan",
                  "definitionId": "def_unknown",
                  "definitionSchemaVersion": 1,
                  "namespace": "config",
                  "handle": "announcement",
                  "recordKind": "metafield",
                  "targetEntityKind": "app",
                  "targetEntityId": "app_1",
                  "recordHandle": null,
                  "values": { "message_text": "orphan" },
                  "revision": 1
                },
                {
                  "id": "rec_public_ok",
                  "definitionId": "def_public",
                  "definitionSchemaVersion": 1,
                  "namespace": "config",
                  "handle": "announcement",
                  "recordKind": "metafield",
                  "targetEntityKind": "app",
                  "targetEntityId": "app_1",
                  "recordHandle": null,
                  "values": { "message_text": "Welcome" },
                  "revision": 2
                }
              ]
            }
        """.trimIndent()

        val decoded = SdkPublicCustomData.fromJsonString(rawJson)
        assertEquals(listOf("def_customer", "def_public", "def_public_customer_mf"), decoded.definitions.map { it.id })
        assertEquals(listOf("rec_public_ok"), decoded.publicRecords.map { it.id })
        assertEquals("Welcome", decoded.publicRecords.single().values["message_text"])
    }

    @Test
    fun customerCustomDataDefenseInDepthFiltersNonCustomerPoliciesAndForeignOwners() {
        val rawJson = """
            {
              "customerId": "0192f1a4-7c1e-7a2b-9c3d-4e5f60718293",
              "definitions": [
                {
                  "id": "def_public_leak",
                  "kind": "metaobject",
                  "targetEntityKind": null,
                  "namespace": "public",
                  "handle": "banner",
                  "schemaVersion": 1,
                  "fieldsSchema": [
                    { "key": "title", "label": "Title", "type": { "kind": "scalar", "scalar": "string" } }
                  ],
                  "accessPolicy": "sdk_public_read"
                },
                {
                  "id": "def_private_leak",
                  "kind": "metafield",
                  "targetEntityKind": "customer",
                  "namespace": "internal",
                  "handle": "risk",
                  "schemaVersion": 1,
                  "fieldsSchema": [
                    { "key": "score", "label": "Score", "type": { "kind": "scalar", "scalar": "int" } }
                  ],
                  "accessPolicy": "private"
                },
                {
                  "id": "def_cust_mf",
                  "kind": "metafield",
                  "targetEntityKind": "customer",
                  "namespace": "prefs",
                  "handle": "saved_theme",
                  "schemaVersion": 1,
                  "fieldsSchema": [
                    { "key": "accent_color", "label": "Accent", "type": { "kind": "scalar", "scalar": "string" } }
                  ],
                  "accessPolicy": "sdk_customer_read"
                },
                {
                  "id": "def_cust_mo",
                  "kind": "metaobject",
                  "targetEntityKind": null,
                  "namespace": "notes",
                  "handle": "bookmark",
                  "schemaVersion": 1,
                  "fieldsSchema": [
                    {
                      "key": "owner_customer",
                      "label": "Owner",
                      "required": true,
                      "indexed": true,
                      "type": { "kind": "ref", "target": "customer" }
                    },
                    {
                      "key": "bookmark_slug",
                      "label": "Slug",
                      "required": true,
                      "indexed": false,
                      "type": { "kind": "scalar", "scalar": "string" }
                    }
                  ],
                  "accessPolicy": "sdk_customer_read"
                },
                {
                  "id": "def_cust_mo_no_owner",
                  "kind": "metaobject",
                  "targetEntityKind": null,
                  "namespace": "notes",
                  "handle": "unowned",
                  "schemaVersion": 1,
                  "fieldsSchema": [
                    { "key": "title", "label": "Title", "required": true, "type": { "kind": "scalar", "scalar": "string" } }
                  ],
                  "accessPolicy": "sdk_customer_read"
                }
              ],
              "records": [
                {
                  "id": "rec_mo_unowned_must_be_dropped",
                  "definitionId": "def_cust_mo_no_owner",
                  "definitionSchemaVersion": 1,
                  "namespace": "notes",
                  "handle": "unowned",
                  "recordKind": "metaobject",
                  "targetEntityKind": null,
                  "targetEntityId": null,
                  "recordHandle": "u1",
                  "values": { "title": "orphan" },
                  "revision": 1
                },
                {
                  "id": "rec_mf_mine",
                  "definitionId": "def_cust_mf",
                  "definitionSchemaVersion": 1,
                  "namespace": "prefs",
                  "handle": "saved_theme",
                  "recordKind": "metafield",
                  "targetEntityKind": "customer",
                  "targetEntityId": "0192f1a4-7c1e-7a2b-9c3d-4e5f60718293",
                  "recordHandle": null,
                  "values": { "accent_color": "#ff00aa" },
                  "revision": 3
                },
                {
                  "id": "rec_mf_other_customer",
                  "definitionId": "def_cust_mf",
                  "definitionSchemaVersion": 1,
                  "namespace": "prefs",
                  "handle": "saved_theme",
                  "recordKind": "metafield",
                  "targetEntityKind": "customer",
                  "targetEntityId": "other-customer-id",
                  "recordHandle": null,
                  "values": { "accent_color": "#000000" },
                  "revision": 1
                },
                {
                  "id": "rec_mo_mine",
                  "definitionId": "def_cust_mo",
                  "definitionSchemaVersion": 1,
                  "namespace": "notes",
                  "handle": "bookmark",
                  "recordKind": "metaobject",
                  "targetEntityKind": null,
                  "targetEntityId": null,
                  "recordHandle": "saved_1",
                  "values": {
                    "owner_customer": "0192f1a4-7c1e-7a2b-9c3d-4e5f60718293",
                    "bookmark_slug": "article_42"
                  },
                  "revision": 2
                },
                {
                  "id": "rec_mo_other_customer",
                  "definitionId": "def_cust_mo",
                  "definitionSchemaVersion": 1,
                  "namespace": "notes",
                  "handle": "bookmark",
                  "recordKind": "metaobject",
                  "targetEntityKind": null,
                  "targetEntityId": null,
                  "recordHandle": "saved_other",
                  "values": {
                    "owner_customer": "someone-else",
                    "bookmark_slug": "secret_doc"
                  },
                  "revision": 1
                }
              ]
            }
        """.trimIndent()

        val decoded = SdkCustomerCustomData.fromJsonString(rawJson)
        assertEquals("0192f1a4-7c1e-7a2b-9c3d-4e5f60718293", decoded.customerId)
        assertEquals(listOf("def_cust_mf", "def_cust_mo", "def_cust_mo_no_owner"), decoded.definitions.map { it.id })
        assertEquals(listOf("rec_mf_mine", "rec_mo_mine"), decoded.records.map { it.id })

        // Round-trip preserves snake_case values cleanly.
        val reparsed = SdkCustomerCustomData.fromJsonString(decoded.toJsonString())
        assertEquals(decoded, reparsed)
    }

    @Test
    fun syncPublishedDecodesCleanlyWithAbsentNullOrPopulatedSdkCustomData() {
        val absent = SyncPublished.fromJson(
            SyncJsonCodec.parseObject(
                """{"tag":"t0","experiences":[],"counted_events":["opened"]}""",
            ),
        )
        assertNull(absent.sdkCustomData)
        assertEquals("t0", absent.tag)

        val explicitNull = SyncPublished.fromJson(
            SyncJsonCodec.parseObject(
                """{"tag":"t1","experiences":[],"counted_events":[],"sdk_custom_data":null}""",
            ),
        )
        assertNull(explicitNull.sdkCustomData)

        val populated = SyncPublished.fromJson(
            SyncJsonCodec.parseObject(
                """
                {
                  "tag": "t2",
                  "experiences": [],
                  "counted_events": [],
                  "sdk_custom_data": {
                    "definitions": [
                      {
                        "id": "def_1",
                        "kind": "metaobject",
                        "targetEntityKind": null,
                        "namespace": "catalog",
                        "handle": "tier_copy",
                        "schemaVersion": 1,
                        "fieldsSchema": [
                          { "key": "badge_text", "label": "Badge", "type": { "kind": "scalar", "scalar": "string" } }
                        ],
                        "accessPolicy": "sdk_public_read"
                      }
                    ],
                    "publicRecords": [
                      {
                        "id": "rec_1",
                        "definitionId": "def_1",
                        "definitionSchemaVersion": 1,
                        "namespace": "catalog",
                        "handle": "tier_copy",
                        "recordKind": "metaobject",
                        "targetEntityKind": null,
                        "targetEntityId": null,
                        "recordHandle": "pro",
                        "values": { "badge_text": "Most Popular" },
                        "revision": 1
                      }
                    ]
                  }
                }
                """.trimIndent(),
            ),
        )
        assertNotNull(populated.sdkCustomData)
        assertEquals(1, populated.sdkCustomData!!.definitions.size)
        assertEquals("Most Popular", populated.sdkCustomData!!.publicRecords.single().values["badge_text"])

        // Round-trip through SyncPublished.toJsonObject -> fromJson preserves sdkCustomData.
        val roundTripped = SyncPublished.fromJson(populated.toJsonObject())
        assertEquals(populated.sdkCustomData, roundTripped.sdkCustomData)
    }

    @Test
    fun filterValidatesHandleRequiresNamespaceAndRejectsInvalidParams() {
        val valid = SdkCustomDataFilter(
            definitionId = " ctd_1 ",
            namespace = " prefs ",
            handle = " saved_theme ",
        ).validateForRequest()
        assertEquals("ctd_1", valid.definitionId)
        assertEquals("prefs", valid.namespace)
        assertEquals("saved_theme", valid.handle)

        val badCases = listOf(
            SdkCustomDataFilter(handle = "saved_theme"),
            SdkCustomDataFilter(definitionId = "   "),
            SdkCustomDataFilter(namespace = ""),
            SdkCustomDataFilter(namespace = "prefs", handle = "  "),
            SdkCustomDataFilter(definitionId = "ctd\u00001"),
            SdkCustomDataFilter(namespace = "a".repeat(257)),
        )
        for (filter in badCases) {
            try {
                filter.validateForRequest()
                fail("Expected SdkCustomDataException.BadRequest for $filter")
            } catch (_: SdkCustomDataException.BadRequest) {
                // expected
            }
        }
    }
}
