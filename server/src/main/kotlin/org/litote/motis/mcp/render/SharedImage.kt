package org.litote.motis.mcp.render

/** An image of the result of a tool ([DeparturesImage], [JourneyImage]), and its text alternative. */
interface SharedImage {
    fun svg(): Svg

    /** Text alternative of the image, for the people who cannot see it. */
    fun altText(): String

    /**
     * The first text of the image its fonts cannot draw (a script other than Latin, Greek and Cyrillic: Chinese,
     * Arabic…), else null: resvg would draw it blank.
     */
    fun undrawableText(): String?
}
