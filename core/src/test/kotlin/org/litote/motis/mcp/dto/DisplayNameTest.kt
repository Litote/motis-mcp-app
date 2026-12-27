package org.litote.motis.mcp.dto

import kotlin.test.Test
import kotlin.test.assertEquals

class DisplayNameTest {
    @Test
    fun `names in capitals get the mixed case`() {
        assertEquals("Lyon Perrache", displayName("LYON PERRACHE"))
        assertEquals("Paris Gare de Lyon", displayName("PARIS GARE DE LYON"))
        assertEquals("Milano Porta Garibaldi", displayName("MILANO PORTA GARIBALDI"))
        assertEquals("Saint-Germain-en-Laye", displayName("SAINT-GERMAIN-EN-LAYE"))
        assertEquals("La Rochelle Ville", displayName("LA ROCHELLE VILLE"))
        assertEquals("L'Isle d'Abeau", displayName("L'ISLE D'ABEAU"))
        assertEquals("Chambéry Challes-les-Eaux", displayName("CHAMBÉRY CHALLES-LES-EAUX"))
        assertEquals("Lyon St Exupéry TGV", displayName("LYON ST EXUPÉRY TGV"))
        assertEquals("Aéroport CDG 2", displayName("AÉROPORT CDG 2"))
        assertEquals("L’Isle d’Abeau", displayName("L’ISLE D’ABEAU"))
        assertEquals("Mt Blanc Terminal B", displayName("MT BLANC TERMINAL B"))
        // a single letter is a word, not an elision, without apostrophe
        assertEquals("Valence", displayName("Estación de tren Valence"))
        assertEquals("Nimes", displayName("Estación de tren NIMES"))
        assertEquals("Figueres Vilafant", displayName("Estación de tren Figueres Vilafant"))
        assertEquals("Lyon A Gare", displayName("LYON A GARE"))
        assertEquals("Terminal B", displayName("TERMINAL B"))
    }

    @Test
    fun `the Gare de of the feeds that start every station with it is dropped`() {
        assertEquals("Clisson", displayName("Gare de Clisson", "fr-breizhgo-ter_87481440"))
        assertEquals("La Haie-Fouassière", displayName("Gare de La Haie-Fouassière", "fr-breizhgo-ter_87481416"))
        assertEquals("Le Pallet", displayName("Gare de Le Pallet", "fr-breizhgo-ter_87481424"))
        assertEquals("Angers Saint-Laud", displayName("Gare d'Angers Saint-Laud", "fr-breizhgo-ter_87484006"))
        assertEquals("Clisson", displayHeadsign("Gare de Clisson", "Gare de Clisson", "fr-breizhgo-ter_87481440"))
        // the full name of a stop of the other feeds, or without stop id
        assertEquals("Gare de Lyon", displayName("Gare de Lyon", "fr-idfm_IDFM:monomodalStopPlace:47900"))
        assertEquals("Gare de Clisson", displayName("Gare de Clisson"))
    }

    @Test
    fun `names in mixed case and numbers are kept`() {
        assertEquals("Lyon Perrache", displayName("Lyon Perrache"))
        assertEquals("Gare Part-Dieu V.Merle", displayName("Gare Part-Dieu V.Merle"))
        assertEquals("847459", displayName("847459"))
        assertEquals("A", displayName("A"))
    }

    @Test
    fun `the mission codes of the Ile-de-France trains stay in capitals`() {
        assertEquals("JUJU", displayHeadsign("JUJU", "Juvisy"))
        assertEquals("VACK", displayHeadsign("VACK", "Versailles Château Rive Gauche"))
        // a name in capitals, the terminus or a word of it
        assertEquals("Roma", displayHeadsign("ROMA", "ROMA TERMINI"))
        assertEquals("Metz", displayHeadsign("METZ", "Metz"))
        assertEquals("Lyon Perrache", displayHeadsign("LYON PERRACHE", "Lyon Perrache"))
    }

    @Test
    fun `the names cut or joined badly by their feed are repaired`() {
        assertEquals("Moûtiers-Salins-Brides-les-Bains", displayName("Moûtiers-Salins-Brides-les-Bai"))
        assertEquals("Visakhapatnam", displayName("Visakhapatnam,  -"))
        assertEquals("Karahia, Zamania", displayName("Karahia,  -Zamania"))
        assertEquals("Paris, Gare-de-Lyon", displayName("Paris, Gare-de-Lyon"))
    }

    @Test
    fun `the codes of the feeds are not shown`() {
        assertEquals("TransDev", displayAgency("TransDev RAIL_5241"))
        assertEquals("CAL CIRCUMETNEA", displayAgency("CAL_CIRCUMETNEA"))
        assertEquals("SNCF VOYAGEURS", displayAgency("SNCF VOYAGEURS"))
        assertEquals("OUIGO Train Classique 4080", displayLine("OUIGO_TC 4080"))
        assertEquals("OUIGO Train Classique", displayLine("OUIGO_TC"))
        assertEquals("205D", displayLine("NULL 205D"))
        assertEquals("", displayLine("NULL"))
        assertEquals("NULLE PART", displayLine("NULLE PART"))
        assertEquals(true, isStopCode("XPB", "BlaBlaCar Bus"))
        assertEquals(false, isStopCode("XPB", "SNCF"))
        assertEquals(false, isStopCode("Paris", "BlaBlaCar Bus"))
    }
}
