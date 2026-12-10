package br.edu.utfpr.dainf.service;

import br.edu.utfpr.dainf.enums.ItemType;
import br.edu.utfpr.dainf.model.Asset;
import br.edu.utfpr.dainf.model.Category;
import br.edu.utfpr.dainf.model.Item;
import br.edu.utfpr.dainf.model.ItemImage;
import br.edu.utfpr.dainf.shared.ApplicationTest;
import br.edu.utfpr.dainf.storage.StorageService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ApplicationTest
@org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
class ItemImageIntegrationTest {
    @Autowired ItemService service;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired MockMvc mvc;
    @MockitoBean StorageService storageService;

    @Test
    void creatingAnItemWithAnImageStoresOneRowInThePermanentFolder() {
        Item item = newItem(category());
        item.setImages(new ArrayList<>(List.of(tempImage("temp/new.jpg"))));

        Long id = service.save(item).getId();

        assertEquals(List.of(id + "/new.jpg"), imageNames(id));
        verify(storageService).moveToPermanentFolder("item", "temp/new.jpg", id + "/new.jpg");
    }

    @Test
    void addingAnImageToAnExistingItemStoresOneRowInThePermanentFolder() {
        Category category = category();
        Long id = service.save(newItem(category)).getId();

        // Same shape as a PUT: a detached entity carrying an image without id.
        Item update = newItem(category);
        update.setId(id);
        update.setImages(new ArrayList<>(List.of(tempImage("temp/added.jpg"))));
        service.save(update);

        assertEquals(List.of(id + "/added.jpg"), imageNames(id));
        verify(storageService).moveToPermanentFolder("item", "temp/added.jpg", id + "/added.jpg");
    }

    @Test
    void puttingASecondImageThroughTheApiStoresOneRowPerImage() throws Exception {
        Category category = category();
        Item item = newItem(category);
        item.setImages(new ArrayList<>(List.of(tempImage("temp/first.jpg"))));
        Long id = service.save(item).getId();
        Long firstId = em.createQuery("select i.id from ItemImage i where i.item.id = :id", Long.class)
                .setParameter("id", id).getSingleResult();
        String body = """
                {"id":%d,"name":"Edited","type":"DURABLE","category":{"id":%d},"images":[
                  {"id":%d,"name":"%d/first.jpg","bucket":"item","contentType":"image/jpeg"},
                  {"name":"temp/second.jpg","bucket":"item","contentType":"image/jpeg"}]}
                """.formatted(id, category.getId(), firstId, id);

        mvc.perform(put("/items/{id}", id).with(user("admin").roles("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());

        assertEquals(List.of(id + "/first.jpg", id + "/second.jpg"),
                imageNames(id).stream().sorted().toList());
    }

    @Test
    void addingAnImageToAnItemWithAnAssetStoresOneRow() throws Exception {
        Category category = category();
        Item item = newItem(category);
        item.setAssets(new ArrayList<>(List.of(new Asset(null, null, "V009", "40312"))));
        Long id = service.save(item).getId();
        Long assetId = em.createQuery("select a.id from Asset a where a.item.id = :id", Long.class)
                .setParameter("id", id).getSingleResult();
        String body = """
                {"id":%d,"name":"Edited","type":"DURABLE","category":{"id":%d},
                  "assets":[{"id":%d,"location":"V009","serialNumber":"40312"}],
                  "images":[{"name":"temp/photo.jpg","bucket":"item","contentType":"image/jpeg"}]}
                """.formatted(id, category.getId(), assetId);

        mvc.perform(put("/items/{id}", id).with(user("admin").roles("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());

        assertEquals(List.of(id + "/photo.jpg"), imageNames(id));
    }

    private Category category() {
        return new TransactionTemplate(transactionManager).execute(status -> {
            Category category = new Category();
            category.setDescription("Images " + UUID.randomUUID());
            em.persist(category);
            return category;
        });
    }

    private Item newItem(Category category) {
        Item item = new Item();
        item.setName("Images " + UUID.randomUUID());
        item.setCategory(category);
        item.setType(ItemType.DURABLE);
        return item;
    }

    private ItemImage tempImage(String name) {
        return new ItemImage(null, null, name, "item", "image/jpeg");
    }

    private List<String> imageNames(Long itemId) {
        return em.createQuery("select i.name from ItemImage i where i.item.id = :id", String.class)
                .setParameter("id", itemId)
                .getResultList();
    }
}
