package org.litote.motis.mcp.render

/** An image of the result of a tool ([DeparturesImage], [JourneyImage]), and its text alternative. */
interface SharedImage {
    fun svg(): Svg

    /** Text alternative of the image, for the people who cannot see it. */
    fun altText(): String

    /**
     * The lines of [altText] after its heading that are results, one each (a departure, an itinerary), before the details
     * that may follow them (the legs of the first itinerary).
     */
    fun altTextResults(): Int = Int.MAX_VALUE

    /**
     * The first text of the image its fonts cannot draw (a script other than Latin, Greek and Cyrillic: Chinese,
     * Arabic…), else null: resvg would draw it blank.
     */
    fun undrawableText(): String?
}
