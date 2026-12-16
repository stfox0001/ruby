package rustcore;

/** Added to every entity: its row in the table of the section it is in. */
public interface Boxed {
    BoxTable rustcore$table();

    int rustcore$row();

    void rustcore$place(BoxTable table, int row);
}
