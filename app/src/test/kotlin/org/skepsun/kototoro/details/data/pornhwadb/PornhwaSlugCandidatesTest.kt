package org.skepsun.kototoro.details.data.pornhwadb

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PornhwaSlugCandidatesTest {

	@Test
	fun `exact slug first, de-numbered variant second`() {
		assertEquals(
			listOf("queen-bee-1", "queen-bee"),
			pornhwaSlugCandidates("Queen Bee 1"),
		)
		assertEquals(
			listOf("18-a-dangerous-deal", "a-dangerous-deal"),
			pornhwaSlugCandidates("18 A Dangerous Deal"),
		)
	}

	@Test
	fun `plain title yields a single candidate`() {
		assertEquals(listOf("queen-bee"), pornhwaSlugCandidates("Queen Bee"))
	}

	@Test
	fun `punctuation is stripped like the previous slug derivation`() {
		assertEquals(
			listOf("kimi-no-na-wa"),
			pornhwaSlugCandidates("Kimi no Na wa!"),
		)
	}
}
